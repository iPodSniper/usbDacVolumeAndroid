# usbDacVolumeAndroid (Android 16 & Motorola Razr Fold Edition)

Unrooted Android app to unlock full hardware output (**Max Boost `007F`**) on the Apple USB-C to 3.5mm Headphone Jack Adapter (`05AC:110A`) and other UAC 1.0 / 2.0 / 3.0 BADD USB-C DACs.

## What's Changed in This Fork (`v3.0`)
- **Android 16 (API 36) & 16 KB page-size ready:** Built with `compileSdk 36` / `targetSdk 36`, NDK `28.2.13676358`, `-Wl,-z,max-page-size=16384`, uncompressed `jniLibs`, and 16 KB `zipalign` for modern 64-bit devices (tested on **Motorola Razr Fold 2026** / Snapdragon 8 Gen 5).
- **Direct Linux `usbfs` `ioctl()` engine (no `libusb` dependency):** Eliminates `libusb` netlink/SELinux crashes on Android 16 and supports **UAC 1.0**, **UAC 2.0**, and **UAC 3.0 BADD** (used by Android 16 on the Apple USB-C adapter).
- **Direct no-detach mode & clean driver handoff:** Tries non-detaching control transfers first with zero audio dropout, falling back cleanly to interface detach/re-attach (`USBDEVFS_DISCONNECT` / `USBDEVFS_CONNECT`) without triggering a destructive USB bus reset.
- **One-tap & automatic Max Boost (`007F`):** Removes the old hex/slider input and always applies Max Boost (`0x7F00` / LE `007F`), with optional automatic launch + apply + close on USB plug-in.
- **Foldable Material 3 UI & Diagnostics:** Edge-to-edge layout adapted for both cover and unfolded inner displays, plus an on-screen Diagnostics Log with timestamps and one-tap copy.

## Usage
1. Download and install `usbDacVolume.apk` from **Releases**.
2. Open **USB DAC Volume** once and tap **Grant Microphone Permission** (required by Android 10–16 so `USB_DEVICE_ATTACHED` can auto-launch for USB adapters with a headset mic interface; the app never records audio).
3. Plug in your Apple USB-C to 3.5mm adapter and approve the USB permission prompt (choose **Always open** if offered).
4. Optionally enable **Close automatically after USB plug-in apply** so plugging in the dongle boosts volume and exits automatically.

## Note for Samsung Devices
> [!NOTE]
> On some Samsung devices (especially Android 17 / One UI 9), applying the volume fix can result in no sound until the audio driver resets. If you get no sound on a Samsung device, simply **unplug the USB-C adapter and plug it back in** to restore audio.

## Credits
Forked from [polhdez/usbDacVolumeAndroid](https://github.com/polhdez/usbDacVolumeAndroid), originally based on [guyman624/usbDacVolumeAndroid](https://github.com/guyman624/usbDacVolumeAndroid) and [ibaiGorordo/libusbAndroidTest](https://github.com/ibaiGorordo/libusbAndroidTest).
