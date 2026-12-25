package com.example.libusbAndroidTest;

import android.Manifest;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Toast;

import androidx.activity.EdgeToEdge;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.content.IntentCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.example.libusbAndroidTest.databinding.ActivityMainBinding;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    private static final String TAG = "UsbDacVolume";
    private static final String PREFS_NAME = "usbDacPrefs";
    private static final String KEY_AUTO_APPLY = "autoApply";
    private static final String KEY_QUIT_AFTER_APPLY = "quitAfterApply";
    private static final String KEY_ROUTE_BOUNCE = "routeBounce";
    private static final String KEY_USE_USB_RESET = "useUsbReset";
    private static final String KEY_LAST_CRASH = "lastCrash";
    private static final int REQUEST_RECORD_AUDIO = 1;
    private static final int APPLE_VENDOR_ID = 0x05AC;

    // Max Boost value: +127.0 dB = 0x7F00 (LE bytes 0x00, 0x7F -> hex "007F")
    private static final int MAX_BOOST_Q8 = 0x7F00;

    // Wait for Android's UsbAlsaManager / AudioFlinger to bring up the USB audio output before
    // detaching snd-usb-audio, then verify the output came back afterwards.
    private static final long AUDIO_POLL_INTERVAL_MS = 200L;
    private static final long AUDIO_POLL_MAX_WAIT_MS = 3000L;
    private static final long AUDIO_EXTRA_SETTLE_MS = 800L;
    private static final long POST_APPLY_VERIFY_MS = 900L;

    private static boolean nativeLoaded = false;
    private static String nativeLoadError = null;

    private static synchronized boolean ensureNativeLoaded() {
        if (nativeLoaded) return true;
        try {
            System.loadLibrary("libusbAndroidTest");
            nativeLoaded = true;
            nativeLoadError = null;
            return true;
        } catch (Throwable t) {
            nativeLoadError = t.getClass().getSimpleName() + ": " + t.getMessage();
            Log.e(TAG, "Failed to load native library", t);
            return false;
        }
    }

    private String actionUsbPermission;

    private ActivityMainBinding binding;
    private UsbManager usbManager;
    private AudioManager audioManager;
    private SharedPreferences prefs;
    private final ExecutorService usbExecutor = Executors.newSingleThreadExecutor();
    private final StringBuilder diagBuffer = new StringBuilder();
    private final long startElapsedMs = SystemClock.elapsedRealtime();

    @Nullable
    private UsbDevice currentDevice;
    private boolean launchedFromUsbAttach = false;
    private boolean receiverRegistered = false;
    private boolean usbOpInFlight = false;
    private boolean autoRecoveryAttempted = false;
    private int attachGeneration = 0;

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            try {
                if (intent == null || intent.getAction() == null) {
                    return;
                }
                String action = intent.getAction();
                appendDiag("Broadcast: " + action);
                if (actionUsbPermission.equals(action)) {
                    UsbDevice device = IntentCompat.getParcelableExtra(
                            intent, UsbManager.EXTRA_DEVICE, UsbDevice.class);
                    boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                    appendDiag("USB perm result: granted=" + granted + " dev=" + (device != null ? device.getDeviceName() : "null"));
                    if (granted && device != null) {
                        onUsbDeviceReady(device);
                    } else {
                        updateStatus("Status: USB permission denied");
                    }
                } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                    UsbDevice detached = IntentCompat.getParcelableExtra(
                            intent, UsbManager.EXTRA_DEVICE, UsbDevice.class);
                    if (detached != null && currentDevice != null
                            && detached.getDeviceId() == currentDevice.getDeviceId()) {
                        attachGeneration++;
                        autoRecoveryAttempted = false;
                        currentDevice = null;
                        binding.deviceNameText.setText("No USB DAC detected");
                        binding.deviceDetailsText.setText("USB DAC disconnected. Plug it back in to apply Max Boost.");
                        updateStatus("Status: Disconnected");
                        binding.applyButton.setEnabled(false);
                        binding.readVolumeButton.setEnabled(false);
                    }
                } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                    UsbDevice attached = IntentCompat.getParcelableExtra(
                            intent, UsbManager.EXTRA_DEVICE, UsbDevice.class);
                    if (attached != null && isAudioDevice(attached)) {
                        launchedFromUsbAttach = true;
                        if (currentDevice == null || currentDevice.getDeviceId() != attached.getDeviceId()) {
                            attachGeneration++;
                            autoRecoveryAttempted = false;
                        }
                        handleTargetDevice(attached);
                    }
                }
            } catch (Throwable t) {
                logException("usbReceiver.onReceive", t);
            }
        }
    };

    public native String inspectNativeDevice(int fileDescriptor, byte[] rawDescriptors);
    public native String readNativeVolume(int fileDescriptor, byte[] rawDescriptors, boolean useUsbReset);
    public native String applyNativeVolume(int fileDescriptor, byte[] rawDescriptors, int targetVolumeQ8, boolean useUsbReset);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        installCrashRecorder();
        EdgeToEdge.enable(this);
        super.onCreate(savedInstanceState);

        actionUsbPermission = getPackageName() + ".USB_PERMISSION";

        binding = ActivityMainBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());

        // Android 16 edge-to-edge + Motorola Razr Fold cutout / taskbar / system bar insets
        final int baseLeft = binding.contentHost.getPaddingLeft();
        final int baseTop = binding.contentHost.getPaddingTop();
        final int baseRight = binding.contentHost.getPaddingRight();
        final int baseBottom = binding.contentHost.getPaddingBottom();
        ViewCompat.setOnApplyWindowInsetsListener(binding.contentHost, (view, windowInsets) -> {
            Insets bars = windowInsets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            view.setPadding(
                    baseLeft + bars.left,
                    baseTop + bars.top,
                    baseRight + bars.right,
                    baseBottom + bars.bottom);
            return windowInsets;
        });

        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);

        setupUiControls();
        showLastCrashIfAny();
        appendDiag("App v2.9 (Max Boost 007F) | Android " + Build.VERSION.RELEASE
                + " (API " + Build.VERSION.SDK_INT + ") | " + Build.MANUFACTURER + " " + Build.MODEL
                + " | routeBounce=" + binding.routeBounceSwitch.isChecked()
                + " | usbReset=" + binding.usbResetSwitch.isChecked());
        if (!ensureNativeLoaded()) {
            appendDiag("NATIVE LOAD FAILED: " + nativeLoadError);
            updateStatus("Error: Native library failed to load");
        } else {
            appendDiag("Native usbfs ioctl library loaded OK");
        }

        registerUsbReceiver();
        updateRecordPermissionUi();
        handleLaunchIntent(getIntent());
    }

    @Override
    protected void onNewIntent(@NonNull Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        appendDiag("onNewIntent: " + intent.getAction());
        handleLaunchIntent(intent);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (receiverRegistered) {
            try {
                unregisterReceiver(usbReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            receiverRegistered = false;
        }
        usbExecutor.shutdownNow();
    }

    private void installCrashRecorder() {
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
                StringWriter sw = new StringWriter();
                throwable.printStackTrace(new PrintWriter(sw));
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                        .edit()
                        .putString(KEY_LAST_CRASH, "Thread " + thread.getName() + ":\n" + sw)
                        .commit();
            } catch (Throwable ignored) {
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable);
            }
        });
    }

    private void showLastCrashIfAny() {
        String lastCrash = prefs.getString(KEY_LAST_CRASH, null);
        if (lastCrash != null && !lastCrash.isEmpty()) {
            appendDiag("=== PREVIOUS CRASH ===\n" + lastCrash + "=== END ===");
            prefs.edit().remove(KEY_LAST_CRASH).apply();
        }
    }

    private void appendDiag(String line) {
        long elapsedMs = SystemClock.elapsedRealtime() - startElapsedMs;
        String stamped = String.format(Locale.US, "[+%dms] %s", elapsedMs, line);
        Log.i(TAG, stamped);
        runOnUiThread(() -> {
            if (binding == null) return;
            if (diagBuffer.length() > 10000) {
                diagBuffer.delete(0, diagBuffer.length() - 7000);
            }
            if (diagBuffer.length() > 0) {
                diagBuffer.append('\n');
            }
            diagBuffer.append(stamped);
            binding.diagLogText.setText(diagBuffer.toString());
        });
    }

    private void logException(String where, Throwable t) {
        Log.e(TAG, "Error in " + where, t);
        String msg = where + ": " + t.getClass().getSimpleName() + ": " + t.getMessage();
        appendDiag("EXC " + msg);
        runOnUiThread(() -> {
            if (!isFinishing() && !isDestroyed()) {
                updateStatus("Error: " + msg);
            }
        });
    }

    private void setupUiControls() {
        boolean defaultRouteBounce = "samsung".equalsIgnoreCase(Build.MANUFACTURER);
        binding.autoApplySwitch.setChecked(prefs.getBoolean(KEY_AUTO_APPLY, true));
        binding.quitAfterApplySwitch.setChecked(prefs.getBoolean(KEY_QUIT_AFTER_APPLY, false));
        binding.quitAfterApplySwitch.setEnabled(binding.autoApplySwitch.isChecked());
        binding.routeBounceSwitch.setChecked(prefs.getBoolean(KEY_ROUTE_BOUNCE, defaultRouteBounce));
        binding.usbResetSwitch.setChecked(prefs.getBoolean(KEY_USE_USB_RESET, false));

        binding.applyButton.setEnabled(false);
        binding.applyButton.setOnClickListener(v -> {
            if (currentDevice == null) {
                scanForUsbAudioDevices();
                return;
            }
            applyMaxBoostToDevice(currentDevice, false, false);
        });

        binding.rescanButton.setOnClickListener(v -> {
            launchedFromUsbAttach = false;
            scanForUsbAudioDevices();
        });

        binding.readVolumeButton.setOnClickListener(v -> {
            if (currentDevice == null) {
                scanForUsbAudioDevices();
                return;
            }
            readVolumeFromDevice(currentDevice);
        });

        binding.autoApplySwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            prefs.edit().putBoolean(KEY_AUTO_APPLY, isChecked).apply();
            binding.quitAfterApplySwitch.setEnabled(isChecked);
        });

        binding.quitAfterApplySwitch.setOnCheckedChangeListener((buttonView, isChecked) ->
                prefs.edit().putBoolean(KEY_QUIT_AFTER_APPLY, isChecked).apply());

        binding.routeBounceSwitch.setOnCheckedChangeListener((buttonView, isChecked) ->
                prefs.edit().putBoolean(KEY_ROUTE_BOUNCE, isChecked).apply());

        binding.usbResetSwitch.setOnCheckedChangeListener((buttonView, isChecked) ->
                prefs.edit().putBoolean(KEY_USE_USB_RESET, isChecked).apply());

        binding.recordPermissionButton.setOnClickListener(v ->
                ActivityCompat.requestPermissions(
                        this,
                        new String[]{Manifest.permission.RECORD_AUDIO},
                        REQUEST_RECORD_AUDIO));

        binding.copyLogButton.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("USB DAC Volume Log", diagBuffer.toString()));
                Toast.makeText(getApplicationContext(), "Diagnostics copied", Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void registerUsbReceiver() {
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(actionUsbPermission);
            filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
            filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
            ContextCompat.registerReceiver(this, usbReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED);
            receiverRegistered = true;
        } catch (Throwable t) {
            logException("registerUsbReceiver", t);
        }
    }

    private void handleLaunchIntent(@Nullable Intent intent) {
        try {
            String action = intent != null ? intent.getAction() : "null";
            appendDiag("Launch action: " + action);
            if (intent != null && UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                launchedFromUsbAttach = true;
                UsbDevice attached = IntentCompat.getParcelableExtra(
                        intent, UsbManager.EXTRA_DEVICE, UsbDevice.class);
                if (attached != null) {
                    if (currentDevice == null || currentDevice.getDeviceId() != attached.getDeviceId()) {
                        attachGeneration++;
                        autoRecoveryAttempted = false;
                    }
                    handleTargetDevice(attached);
                    return;
                }
            } else {
                launchedFromUsbAttach = false;
            }
            scanForUsbAudioDevices();
        } catch (Throwable t) {
            logException("handleLaunchIntent", t);
        }
    }

    private void scanForUsbAudioDevices() {
        try {
            if (usbManager == null) {
                updateStatus("Status: USB Host service unavailable");
                return;
            }
            HashMap<String, UsbDevice> deviceList = usbManager.getDeviceList();
            appendDiag("USB scan found " + deviceList.size() + " device(s)");
            UsbDevice preferred = null;
            for (UsbDevice device : deviceList.values()) {
                appendDiag(String.format(Locale.US, "  dev %04X:%04X cls=%d ifs=%d name=%s",
                        device.getVendorId(), device.getProductId(),
                        device.getDeviceClass(), device.getInterfaceCount(),
                        device.getProductName()));
                if (device.getVendorId() == APPLE_VENDOR_ID && isAudioDevice(device)) {
                    preferred = device;
                    break;
                }
                if (preferred == null && isAudioDevice(device)) {
                    preferred = device;
                }
            }

            if (preferred != null) {
                handleTargetDevice(preferred);
            } else {
                currentDevice = null;
                binding.deviceNameText.setText("No USB DAC detected");
                binding.deviceDetailsText.setText("Plug in your Apple USB-C adapter or USB audio DAC, then tap Scan.");
                updateStatus("Status: Waiting for USB DAC");
                binding.applyButton.setEnabled(false);
                binding.readVolumeButton.setEnabled(false);
            }
        } catch (Throwable t) {
            logException("scanForUsbAudioDevices", t);
        }
    }

    private boolean isAudioDevice(@NonNull UsbDevice device) {
        if (device.getDeviceClass() == UsbConstants.USB_CLASS_AUDIO) {
            return true;
        }
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            UsbInterface intf = device.getInterface(i);
            if (intf.getInterfaceClass() == UsbConstants.USB_CLASS_AUDIO) {
                return true;
            }
        }
        return false;
    }

    private void handleTargetDevice(@NonNull UsbDevice device) {
        try {
            currentDevice = device;
            String displayName = device.getProductName() != null
                    ? device.getProductName()
                    : String.format(Locale.US, "USB DAC (%04X:%04X)", device.getVendorId(), device.getProductId());
            binding.deviceNameText.setText(displayName);

            boolean hasPerm = usbManager != null && usbManager.hasPermission(device);
            boolean hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED;
            appendDiag("Target: " + displayName + " hasUsbPerm=" + hasPerm + " hasMicPerm=" + hasMic);

            if (hasPerm) {
                onUsbDeviceReady(device);
            } else {
                updateStatus("Status: Requesting USB permission…");
                requestUsbPermission(device);
            }
        } catch (Throwable t) {
            logException("handleTargetDevice", t);
        }
    }

    private void requestUsbPermission(@NonNull UsbDevice device) {
        try {
            Intent permissionIntent = new Intent(actionUsbPermission);
            permissionIntent.setPackage(getPackageName());

            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                flags |= PendingIntent.FLAG_MUTABLE;
            }
            PendingIntent pendingIntent = PendingIntent.getBroadcast(this, 0, permissionIntent, flags);
            usbManager.requestPermission(device, pendingIntent);
        } catch (Throwable t) {
            logException("requestUsbPermission", t);
        }
    }

    private void onUsbDeviceReady(@NonNull UsbDevice device) {
        if (usbOpInFlight) {
            return;
        }
        if (!ensureNativeLoaded()) {
            updateStatus("Error: Native library failed: " + nativeLoadError);
            return;
        }
        currentDevice = device;
        usbOpInFlight = true;
        binding.applyButton.setEnabled(false);
        binding.readVolumeButton.setEnabled(false);
        updateStatus("Status: Inspecting USB DAC…");

        final boolean shouldAutoApply = binding.autoApplySwitch.isChecked();
        final boolean shouldAutoClose = launchedFromUsbAttach && binding.quitAfterApplySwitch.isChecked();
        final int opGen = attachGeneration;

        usbExecutor.execute(() -> {
            UsbDeviceConnection connection = null;
            String inspectResult;
            try {
                connection = usbManager.openDevice(device);
                if (connection == null) {
                    inspectResult = "ERR|openDevice() returned null — grant Microphone permission and retry";
                } else {
                    int fd = connection.getFileDescriptor();
                    byte[] raw = connection.getRawDescriptors();
                    appendDiag("Inspecting fd=" + fd + " rawLen=" + (raw != null ? raw.length : 0));
                    inspectResult = inspectNativeDevice(fd, raw);
                }
            } catch (Throwable t) {
                Log.e(TAG, "USB inspect error", t);
                inspectResult = "ERR|" + t.getClass().getSimpleName() + ": " + t.getMessage();
            } finally {
                if (connection != null) {
                    try {
                        connection.close();
                    } catch (Throwable ignored) {
                    }
                }
            }

            final String finalInspect = inspectResult;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                usbOpInFlight = false;
                appendDiag("Inspect -> " + finalInspect);
                String[] parts = finalInspect.split("\\|");
                if (parts.length >= 5 && "OK".equals(parts[0])) {
                    String uacLabel = parts[1];
                    String fuInfo = parts[2];
                    boolean gotDirectVol = "1".equals(parts[3]);
                    int curQ8 = parseIntSafe(parts[4], 0);
                    binding.deviceDetailsText.setText(
                            String.format(Locale.US, "VID:PID %04X:%04X  •  %s  •  %s",
                                    device.getVendorId(), device.getProductId(), uacLabel, fuInfo));
                    binding.applyButton.setEnabled(true);
                    binding.readVolumeButton.setEnabled(true);
                    if (gotDirectVol) {
                        updateStatus(String.format(Locale.US, "Status: Connected (%s) • Current HW: %+.1f dB",
                                uacLabel, curQ8 / 256.0f));
                    } else {
                        updateStatus("Status: Connected (" + uacLabel + ")");
                    }

                    if (shouldAutoApply) {
                        if (launchedFromUsbAttach) {
                            appendDiag("Waiting for Android USB audio output (now: " + describeUsbAudioOutputs() + ")");
                            updateStatus("Status: Waiting for Android USB audio…");
                            waitForAudioOutputThenApply(device, shouldAutoClose, opGen, SystemClock.elapsedRealtime());
                        } else {
                            appendDiag("Audio outputs before apply: " + describeUsbAudioOutputs());
                            applyMaxBoostToDevice(device, shouldAutoClose, false);
                        }
                    }
                } else {
                    String errMsg = parts.length >= 2 ? parts[1] : finalInspect;
                    binding.deviceDetailsText.setText(
                            String.format(Locale.US, "VID:PID %04X:%04X", device.getVendorId(), device.getProductId()));
                    updateStatus("Error: " + errMsg);
                    binding.applyButton.setEnabled(true);
                    binding.readVolumeButton.setEnabled(true);
                }
            });
        });
    }

    private void waitForAudioOutputThenApply(@NonNull UsbDevice device, boolean closeWhenDone, int gen, long waitStartMs) {
        if (isFinishing() || isDestroyed() || gen != attachGeneration
                || currentDevice == null || currentDevice.getDeviceId() != device.getDeviceId()) {
            return;
        }
        long waitedMs = SystemClock.elapsedRealtime() - waitStartMs;
        if (hasUsbAudioOutput()) {
            appendDiag("USB audio output ready after " + waitedMs + "ms: " + describeUsbAudioOutputs()
                    + "; settling " + AUDIO_EXTRA_SETTLE_MS + "ms");
            updateStatus("Status: USB audio ready, settling…");
            binding.getRoot().postDelayed(() -> {
                if (!isFinishing() && !isDestroyed() && gen == attachGeneration
                        && currentDevice != null && currentDevice.getDeviceId() == device.getDeviceId()) {
                    applyMaxBoostToDevice(device, closeWhenDone, false);
                }
            }, AUDIO_EXTRA_SETTLE_MS);
            return;
        }
        if (waitedMs < AUDIO_POLL_MAX_WAIT_MS) {
            binding.getRoot().postDelayed(
                    () -> waitForAudioOutputThenApply(device, closeWhenDone, gen, waitStartMs),
                    AUDIO_POLL_INTERVAL_MS);
        } else {
            appendDiag("USB audio wait timed out after " + waitedMs + "ms (outputs=" + describeUsbAudioOutputs()
                    + "); applying anyway");
            applyMaxBoostToDevice(device, closeWhenDone, false);
        }
    }

    private void schedulePostApplyAudioCheck(@NonNull UsbDevice device, boolean closeWhenDone, boolean wasRecovery, int gen) {
        binding.getRoot().postDelayed(() -> {
            if (isFinishing() || isDestroyed() || gen != attachGeneration
                    || currentDevice == null || currentDevice.getDeviceId() != device.getDeviceId()) {
                return;
            }
            boolean hasUsb = hasUsbAudioOutput();
            appendDiag("Audio outputs after " + (wasRecovery ? "recovery" : "apply") + ": " + describeUsbAudioOutputs());
            if (!hasUsb && !wasRecovery && !autoRecoveryAttempted) {
                autoRecoveryAttempted = true;
                appendDiag("USB audio output missing after apply — running automatic recovery pass");
                updateStatus("Status: Re-initializing USB audio output…");
                applyMaxBoostToDevice(device, closeWhenDone, true);
                return;
            }
            if (closeWhenDone) {
                finishAndRemoveTask();
            }
        }, POST_APPLY_VERIFY_MS);
    }

    @Nullable
    private AudioDeviceInfo findUsbAudioOutput() {
        if (audioManager == null) {
            return null;
        }
        AudioDeviceInfo[] outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        for (AudioDeviceInfo info : outputs) {
            int type = info.getType();
            if (type == AudioDeviceInfo.TYPE_USB_HEADSET || type == AudioDeviceInfo.TYPE_USB_DEVICE) {
                return info;
            }
        }
        return null;
    }

    private boolean hasUsbAudioOutput() {
        return findUsbAudioOutput() != null;
    }

    private String describeUsbAudioOutputs() {
        if (audioManager == null) {
            return "audioMgr=null";
        }
        AudioDeviceInfo[] outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        StringBuilder usbSb = new StringBuilder();
        StringBuilder allSb = new StringBuilder();
        for (AudioDeviceInfo info : outputs) {
            int type = info.getType();
            if (allSb.length() > 0) allSb.append(',');
            allSb.append(type);
            if (type == AudioDeviceInfo.TYPE_USB_HEADSET || type == AudioDeviceInfo.TYPE_USB_DEVICE) {
                if (usbSb.length() > 0) usbSb.append(',');
                String label = (type == AudioDeviceInfo.TYPE_USB_HEADSET) ? "USB_HEADSET" : "USB_DEVICE";
                usbSb.append(label)
                        .append("(id=").append(info.getId())
                        .append(",addr=").append(info.getAddress())
                        .append(',').append(info.getProductName()).append(')');
            }
        }
        if (usbSb.length() > 0) {
            return usbSb.toString();
        }
        return "none(types=" + allSb + ")";
    }

    @Nullable
    private AudioFocusRequest prepareAudioRouteForUsb() {
        if (audioManager == null) {
            return null;
        }
        AudioFocusRequest focusReq = null;
        try {
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();
            focusReq = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(attrs)
                    .setOnAudioFocusChangeListener(focusChange -> {
                    })
                    .build();
            int focusRes = audioManager.requestAudioFocus(focusReq);
            audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);

            String commResult = "n/a";
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                List<AudioDeviceInfo> commDevs = audioManager.getAvailableCommunicationDevices();
                AudioDeviceInfo speaker = null;
                for (AudioDeviceInfo dev : commDevs) {
                    if (dev.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                        speaker = dev;
                        break;
                    }
                }
                if (speaker != null) {
                    boolean setOk = audioManager.setCommunicationDevice(speaker);
                    commResult = "spk(id=" + speaker.getId() + ",ok=" + setOk + ")";
                } else {
                    commResult = "noSpk";
                }
            }
            appendDiag("Route bounce PRE: focus=" + focusRes + " mode=" + audioManager.getMode()
                    + " comm=" + commResult);
            SystemClock.sleep(350);
        } catch (Throwable t) {
            appendDiag("Route bounce PRE err: " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
        return focusReq;
    }

    private void restoreAudioRouteAfterUsb(@Nullable AudioFocusRequest focusReq) {
        if (audioManager == null) {
            return;
        }
        try {
            SystemClock.sleep(450);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice();
            }
            audioManager.setMode(AudioManager.MODE_NORMAL);
            if (focusReq != null) {
                audioManager.abandonAudioFocusRequest(focusReq);
            }

            // Kick AudioFlinger / HAL with a short silent AudioTrack routed to the USB headset
            AudioDeviceInfo usbOut = findUsbAudioOutput();
            String kickInfo = "noUsbOut";
            if (usbOut != null) {
                AudioTrack track = null;
                try {
                    int sampleRate = 48000;
                    int minBuf = AudioTrack.getMinBufferSize(
                            sampleRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
                    int framesBytes = Math.max(minBuf, sampleRate * 4 / 10); // ~100ms
                    AudioAttributes attrs = new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build();
                    AudioFormat fmt = new AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build();
                    track = new AudioTrack.Builder()
                            .setAudioAttributes(attrs)
                            .setAudioFormat(fmt)
                            .setTransferMode(AudioTrack.MODE_STREAM)
                            .setBufferSizeInBytes(framesBytes)
                            .build();
                    boolean prefOk = track.setPreferredDevice(usbOut);
                    byte[] silence = new byte[framesBytes];
                    track.play();
                    int written = track.write(silence, 0, silence.length);
                    SystemClock.sleep(100);
                    AudioDeviceInfo routed = track.getRoutedDevice();
                    kickInfo = "pref=" + prefOk + ",wr=" + written
                            + ",routed=" + (routed != null ? (routed.getType() + ":" + routed.getId() + ":" + routed.getAddress()) : "null");
                    track.stop();
                } catch (Throwable tt) {
                    kickInfo = "err:" + tt.getClass().getSimpleName() + ":" + tt.getMessage();
                } finally {
                    if (track != null) {
                        try {
                            track.release();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
            appendDiag("Route bounce POST: mode=" + audioManager.getMode() + " kick=" + kickInfo);
        } catch (Throwable t) {
            appendDiag("Route bounce POST err: " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private void readVolumeFromDevice(@NonNull UsbDevice device) {
        if (usbOpInFlight) {
            return;
        }
        if (!ensureNativeLoaded()) {
            updateStatus("Error: Native library failed: " + nativeLoadError);
            return;
        }
        if (usbManager == null || !usbManager.hasPermission(device)) {
            requestUsbPermission(device);
            return;
        }

        usbOpInFlight = true;
        binding.applyButton.setEnabled(false);
        binding.readVolumeButton.setEnabled(false);
        updateStatus("Status: Reading current DAC volume…");
        final boolean useUsbReset = binding.usbResetSwitch.isChecked();
        final boolean doRouteBounce = binding.routeBounceSwitch.isChecked();

        usbExecutor.execute(() -> {
            UsbDeviceConnection connection = null;
            AudioFocusRequest focusReq = null;
            String readResult;
            try {
                if (doRouteBounce) {
                    focusReq = prepareAudioRouteForUsb();
                }
                connection = usbManager.openDevice(device);
                if (connection == null) {
                    readResult = "ERR|openDevice() returned null";
                } else {
                    int fd = connection.getFileDescriptor();
                    byte[] raw = connection.getRawDescriptors();
                    readResult = readNativeVolume(fd, raw, useUsbReset);
                }
            } catch (Throwable t) {
                Log.e(TAG, "USB read error", t);
                readResult = "ERR|" + t.getClass().getSimpleName() + ": " + t.getMessage();
            } finally {
                if (connection != null) {
                    try {
                        connection.close();
                    } catch (Throwable ignored) {
                    }
                }
                if (doRouteBounce) {
                    restoreAudioRouteAfterUsb(focusReq);
                }
            }

            final String finalRead = readResult;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                usbOpInFlight = false;
                binding.applyButton.setEnabled(true);
                binding.readVolumeButton.setEnabled(true);
                appendDiag("Read -> " + finalRead);

                String[] parts = finalRead.split("\\|");
                if (parts.length >= 4 && "OK".equals(parts[0])) {
                    int curQ8 = parseIntSafe(parts[1], 0);
                    String mode = parts[2];
                    String uacLabel = parts[3];
                    String msg = String.format(Locale.US, "Current HW volume: %+.1f dB (%s, %s)",
                            curQ8 / 256.0f, uacLabel, mode);
                    updateStatus(msg);
                    Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_SHORT).show();
                } else {
                    String errMsg = parts.length >= 2 ? parts[1] : finalRead;
                    updateStatus("Error: " + errMsg);
                }
            });
        });
    }

    private void applyMaxBoostToDevice(@NonNull UsbDevice device, boolean closeWhenDone, boolean isRecovery) {
        if (usbOpInFlight) {
            return;
        }
        if (!ensureNativeLoaded()) {
            updateStatus("Error: Native library failed: " + nativeLoadError);
            return;
        }
        if (usbManager == null || !usbManager.hasPermission(device)) {
            requestUsbPermission(device);
            return;
        }

        usbOpInFlight = true;
        binding.applyButton.setEnabled(false);
        binding.readVolumeButton.setEnabled(false);
        updateStatus(isRecovery ? "Status: Recovering USB audio (007F)…" : "Status: Applying Max Boost (007F)…");
        final boolean useUsbReset = binding.usbResetSwitch.isChecked();
        final boolean doRouteBounce = binding.routeBounceSwitch.isChecked();
        final int opGen = attachGeneration;

        usbExecutor.execute(() -> {
            UsbDeviceConnection connection = null;
            AudioFocusRequest focusReq = null;
            String applyResult;
            try {
                if (doRouteBounce) {
                    focusReq = prepareAudioRouteForUsb();
                }
                connection = usbManager.openDevice(device);
                if (connection == null) {
                    applyResult = "ERR|openDevice() returned null — grant Microphone permission and retry";
                } else {
                    int fd = connection.getFileDescriptor();
                    byte[] raw = connection.getRawDescriptors();
                    appendDiag((isRecovery ? "Recovery: " : "")
                            + "Applying Max Boost (007F / targetQ8=" + MAX_BOOST_Q8
                            + ", routeBounce=" + doRouteBounce + ", reset=" + useUsbReset + ") fd=" + fd);
                    applyResult = applyNativeVolume(fd, raw, MAX_BOOST_Q8, useUsbReset);
                }
            } catch (Throwable t) {
                Log.e(TAG, "USB apply error", t);
                applyResult = "ERR|" + t.getClass().getSimpleName() + ": " + t.getMessage();
            } finally {
                if (connection != null) {
                    try {
                        connection.close();
                    } catch (Throwable ignored) {
                    }
                }
                if (doRouteBounce) {
                    restoreAudioRouteAfterUsb(focusReq);
                }
            }

            final String finalResult = applyResult;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                usbOpInFlight = false;
                binding.applyButton.setEnabled(true);
                binding.readVolumeButton.setEnabled(true);
                appendDiag("Apply -> " + finalResult);

                String[] parts = finalResult.split("\\|");
                if (parts.length >= 11 && "OK".equals(parts[0])) {
                    int verifiedQ8 = parseIntSafe(parts[2], MAX_BOOST_Q8);
                    boolean verified = "1".equals(parts[3]);
                    String uacLabel = parts[7];
                    boolean hasBefore = "1".equals(parts[8]);
                    int beforeQ8 = parseIntSafe(parts[9], 0);
                    String mode = parts[10];

                    String beforePart = hasBefore
                            ? String.format(Locale.US, "Before: %+.1f dB → ", beforeQ8 / 256.0f)
                            : "";
                    String nowPart = verified
                            ? String.format(Locale.US, "Max Boost applied (DAC: %+.1f dB)", verifiedQ8 / 256.0f)
                            : "Max Boost applied (007F)";
                    String msg = String.format(Locale.US, "%s%s (%s, %s)", beforePart, nowPart, uacLabel, mode);
                    updateStatus(msg);
                    Toast.makeText(getApplicationContext(),
                            isRecovery ? "Max Boost applied (recovered)!" : "Max Boost applied!",
                            Toast.LENGTH_SHORT).show();

                    schedulePostApplyAudioCheck(device, closeWhenDone, isRecovery, opGen);
                } else {
                    String errMsg = parts.length >= 2 ? parts[1] : finalResult;
                    updateStatus("Error: " + errMsg);
                    Toast.makeText(getApplicationContext(), errMsg, Toast.LENGTH_LONG).show();
                }
            });
        });
    }

    private int parseIntSafe(String s, int fallback) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private void updateStatus(String text) {
        binding.statusText.setText(text);
    }

    private void updateRecordPermissionUi() {
        boolean granted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
        if (granted) {
            binding.recordPermissionButton.setEnabled(false);
            binding.recordPermissionButton.setText("Microphone Permission Granted");
            binding.recordPermissionStatus.setText(
                    "Granted. Android will allow automatic launch when you plug in your Apple USB-C adapter. This app never records audio.");
        } else {
            binding.recordPermissionButton.setEnabled(true);
            binding.recordPermissionButton.setText("Grant Microphone Permission");
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_RECORD_AUDIO) {
            updateRecordPermissionUi();
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            appendDiag("RECORD_AUDIO result: granted=" + granted);
            if (granted) {
                scanForUsbAudioDevices();
            }
        }
    }
}