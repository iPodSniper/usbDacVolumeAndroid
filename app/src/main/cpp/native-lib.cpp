#include <jni.h>
#include <android/log.h>
#include <dirent.h>
#include <linux/usbdevice_fs.h>
#include <sys/ioctl.h>
#include <unistd.h>

#include <algorithm>
#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <sstream>
#include <string>
#include <unordered_set>
#include <vector>

#define LOG_TAG "UsbDacVolume"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr uint8_t USB_DT_CONFIG = 0x02;
constexpr uint8_t USB_DT_INTERFACE = 0x04;
constexpr uint8_t USB_DT_CS_INTERFACE = 0x24;

constexpr uint8_t USB_CLASS_AUDIO = 0x01;
constexpr uint8_t USB_SUBCLASS_AUDIOCONTROL = 0x01;

constexpr uint8_t UAC_PROTO_1 = 0x00;
constexpr uint8_t UAC_PROTO_2 = 0x20;
constexpr uint8_t UAC_PROTO_3 = 0x30;

constexpr uint8_t AC_OUTPUT_TERMINAL = 0x03;
constexpr uint8_t AC_FEATURE_UNIT = 0x06;
constexpr uint8_t FU_MUTE_CONTROL = 0x01;
constexpr uint8_t FU_VOLUME_CONTROL = 0x02;

constexpr uint8_t UAC1_SET_CUR = 0x01;
constexpr uint8_t UAC1_GET_CUR = 0x81;
constexpr uint8_t UAC1_GET_MIN = 0x82;
constexpr uint8_t UAC1_GET_MAX = 0x83;
constexpr uint8_t UAC1_GET_RES = 0x84;

constexpr uint8_t UAC2_CS_CUR = 0x01;
constexpr uint8_t UAC2_CS_RANGE = 0x02;

constexpr uint8_t REQ_STD_DEV_IN = 0x80;
constexpr uint8_t REQ_GET_CONFIGURATION = 0x08;
constexpr uint8_t REQ_CLASS_IFACE_OUT = 0x21;
constexpr uint8_t REQ_CLASS_IFACE_IN = 0xA1;
constexpr uint8_t REQ_CLASS_DEV_OUT = 0x20;
constexpr uint8_t REQ_CLASS_DEV_IN = 0xA0;
constexpr uint8_t REQ_CLASS_OTHER_OUT = 0x23;
constexpr uint8_t REQ_CLASS_OTHER_IN = 0xA3;

constexpr uint32_t USB_TIMEOUT_MS = 1000;

std::string read_alsa_snapshot() {
    std::ostringstream oss;
    // 1. Try /proc/asound/cards
    std::ifstream cards("/proc/asound/cards");
    if (cards.is_open()) {
        std::string line;
        bool any = false;
        oss << "cards[";
        while (std::getline(cards, line)) {
            if (!line.empty() && line.find("]: ") != std::string::npos) {
                size_t start = line.find_first_not_of(" \t");
                if (start != std::string::npos) {
                    if (any) oss << " / ";
                    oss << line.substr(start, std::min<size_t>(48, line.size() - start));
                    any = true;
                }
            }
        }
        if (!any) oss << "empty";
        oss << "]";
    } else {
        oss << "cards=err(" << errno << ")";
    }

    // 2. Try /sys/class/sound (lists cardN and pcmC*D*p even if /proc/asound is restricted)
    DIR *dir = opendir("/sys/class/sound");
    if (dir != nullptr) {
        std::vector<std::string> entries;
        struct dirent *ent;
        while ((ent = readdir(dir)) != nullptr) {
            std::string name(ent->d_name);
            if (name.rfind("card", 0) == 0 || name.rfind("pcmC", 0) == 0) {
                entries.push_back(name);
            }
        }
        closedir(dir);
        std::sort(entries.begin(), entries.end());
        oss << " sys[";
        for (size_t i = 0; i < entries.size(); ++i) {
            if (i > 0) oss << ",";
            oss << entries[i];
        }
        oss << "]";
    } else {
        oss << " sys=err(" << errno << ")";
    }
    return oss.str();
}

uint16_t read_le16(const uint8_t *p) {
    return static_cast<uint16_t>(p[0]) | (static_cast<uint16_t>(p[1]) << 8);
}

int16_t read_le16_signed(const uint8_t *p) {
    return static_cast<int16_t>(read_le16(p));
}

uint32_t read_le32(const uint8_t *p) {
    return static_cast<uint32_t>(p[0]) |
           (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) |
           (static_cast<uint32_t>(p[3]) << 24);
}

int usb_control_transfer(int fd, uint8_t bmRequestType, uint8_t bRequest,
                         uint16_t wValue, uint16_t wIndex,
                         void *data, uint16_t wLength, int &errOut) {
    struct usbdevfs_ctrltransfer ctrl{};
    ctrl.bRequestType = bmRequestType;
    ctrl.bRequest = bRequest;
    ctrl.wValue = wValue;
    ctrl.wIndex = wIndex;
    ctrl.wLength = wLength;
    ctrl.timeout = USB_TIMEOUT_MS;
    ctrl.data = data;

    int ret = ioctl(fd, USBDEVFS_CONTROL, &ctrl);
    if (ret < 0) {
        errOut = errno;
        return -1;
    }
    errOut = 0;
    return ret;
}

std::vector<uint8_t> read_descriptors_from_fd(int fd) {
    std::vector<uint8_t> out;
    if (lseek(fd, 0, SEEK_SET) < 0) {
        return out;
    }
    uint8_t chunk[512];
    for (int iter = 0; iter < 64; ++iter) {
        ssize_t n = read(fd, chunk, sizeof(chunk));
        if (n <= 0) break;
        out.insert(out.end(), chunk, chunk + n);
        if (n < static_cast<ssize_t>(sizeof(chunk))) break;
    }
    return out;
}

struct FeatureUnitInfo {
    uint8_t unitId = 0;
    uint8_t sourceId = 0;
    std::vector<uint8_t> volumeChannels;
};

struct DacControlTarget {
    bool foundAudioControl = false;
    int activeConfigValue = -1;
    int acInterfaceNum = 0;
    uint8_t protocol = UAC_PROTO_1;
    bool isUac3Badd = false;
    uint8_t featureUnitId = 2;
    std::vector<uint8_t> channels = {1, 2};
    std::vector<int> allAudioInterfaces;
    std::string uacLabel = "UAC (default)";
    std::string trace;
};

bool is_playback_terminal_type(uint16_t terminalType) {
    return (terminalType >= 0x0300 && terminalType <= 0x04FF);
}

std::string summarize_config_block(uint8_t cfgVal, const uint8_t *buf, size_t len) {
    std::ostringstream oss;
    oss << "c" << static_cast<int>(cfgVal) << "[";
    std::unordered_set<int> seenIf;
    bool first = true;
    size_t pos = 0;
    while (pos + 2 <= len) {
        uint8_t bLen = buf[pos];
        uint8_t bType = buf[pos + 1];
        if (bLen < 2 || pos + bLen > len) break;
        if (bType == USB_DT_INTERFACE && bLen >= 9) {
            uint8_t ifNum = buf[pos + 2];
            if (seenIf.insert(ifNum).second) {
                if (!first) oss << ",";
                first = false;
                oss << static_cast<int>(ifNum) << ":"
                    << static_cast<int>(buf[pos + 5]) << "/"
                    << static_cast<int>(buf[pos + 6]) << "/"
                    << std::hex << static_cast<int>(buf[pos + 7]) << std::dec;
            }
        }
        pos += bLen;
    }
    oss << "]";
    return oss.str();
}

void parse_config_block(const uint8_t *buf, size_t len, DacControlTarget &target) {
    bool inAcInterface = false;
    bool sawCsInAc = false;
    std::unordered_set<int> seenAudioIfs;
    std::unordered_set<uint8_t> playbackSources;
    std::vector<FeatureUnitInfo> featureUnits;

    size_t pos = 0;
    while (pos + 2 <= len) {
        uint8_t bLen = buf[pos];
        uint8_t bType = buf[pos + 1];
        if (bLen < 2 || pos + bLen > len) break;

        if (bType == USB_DT_INTERFACE && bLen >= 9) {
            uint8_t ifNum = buf[pos + 2];
            uint8_t altSet = buf[pos + 3];
            uint8_t ifClass = buf[pos + 5];
            uint8_t ifSubClass = buf[pos + 6];
            uint8_t ifProto = buf[pos + 7];

            if (ifClass == USB_CLASS_AUDIO) {
                if (seenAudioIfs.insert(ifNum).second) {
                    target.allAudioInterfaces.push_back(ifNum);
                }
                if (ifSubClass == USB_SUBCLASS_AUDIOCONTROL && altSet == 0 && !target.foundAudioControl) {
                    target.foundAudioControl = true;
                    target.acInterfaceNum = ifNum;
                    target.protocol = ifProto;
                    inAcInterface = true;
                } else {
                    inAcInterface = false;
                }
            } else {
                inAcInterface = false;
            }
        } else if (bType == USB_DT_CS_INTERFACE && inAcInterface && bLen >= 3) {
            sawCsInAc = true;
            uint8_t subType = buf[pos + 2];
            const bool isUac2 = (target.protocol == UAC_PROTO_2);
            const bool isUac1 = (target.protocol == UAC_PROTO_1);

            if ((isUac1 || isUac2) && subType == AC_OUTPUT_TERMINAL && bLen >= 9) {
                uint16_t wTerminalType = read_le16(buf + pos + 4);
                uint8_t bSourceID = buf[pos + 7];
                if (is_playback_terminal_type(wTerminalType)) {
                    playbackSources.insert(bSourceID);
                }
            } else if ((isUac1 || isUac2) && subType == AC_FEATURE_UNIT) {
                FeatureUnitInfo fu;
                if (isUac1 && bLen >= 7) {
                    fu.unitId = buf[pos + 3];
                    fu.sourceId = buf[pos + 4];
                    uint8_t ctrlSize = buf[pos + 5];
                    if (ctrlSize >= 1) {
                        int numEntries = (bLen - 7) / ctrlSize;
                        for (int ch = 0; ch < numEntries; ++ch) {
                            if ((buf[pos + 6 + ch * ctrlSize] & 0x02) != 0) {
                                fu.volumeChannels.push_back(static_cast<uint8_t>(ch));
                            }
                        }
                    }
                } else if (isUac2 && bLen >= 10) {
                    fu.unitId = buf[pos + 3];
                    fu.sourceId = buf[pos + 4];
                    int numEntries = (bLen - 6) / 4;
                    for (int ch = 0; ch < numEntries; ++ch) {
                        uint32_t ctrl = read_le32(buf + pos + 5 + ch * 4);
                        if (((ctrl >> 2) & 0x03) == 0x03) {
                            fu.volumeChannels.push_back(static_cast<uint8_t>(ch));
                        }
                    }
                }
                if (!fu.volumeChannels.empty()) {
                    featureUnits.push_back(std::move(fu));
                }
            }
        }
        pos += bLen;
    }

    if (target.allAudioInterfaces.empty()) {
        target.allAudioInterfaces.push_back(0);
    }

    if (!target.foundAudioControl) {
        target.uacLabel = "UAC (default)";
        return;
    }

    if (target.protocol == UAC_PROTO_3) {
        target.isUac3Badd = !sawCsInAc;
        target.featureUnitId = 2;
        target.channels = {1, 2};
        target.uacLabel = target.isUac3Badd ? "UAC 3.0 (BADD)" : "UAC 3.0";
        return;
    }

    if (target.protocol == UAC_PROTO_2 || target.protocol == UAC_PROTO_1) {
        target.uacLabel = (target.protocol == UAC_PROTO_2) ? "UAC 2.0" : "UAC 1.0";
        const FeatureUnitInfo *chosen = nullptr;
        for (const auto &fu : featureUnits) {
            if (playbackSources.count(fu.unitId) > 0) {
                chosen = &fu;
                break;
            }
        }
        if (chosen == nullptr && !featureUnits.empty()) {
            chosen = &featureUnits.front();
        }
        if (chosen != nullptr) {
            target.featureUnitId = chosen->unitId;
            target.channels = chosen->volumeChannels;
            if (target.channels.size() > 1 && target.channels.front() == 0) {
                target.channels.erase(target.channels.begin());
            }
        }
        return;
    }

    char protoBuf[32];
    std::snprintf(protoBuf, sizeof(protoBuf), "UAC (0x%02X)", target.protocol);
    target.uacLabel = protoBuf;
}

DacControlTarget discover_dac_target(int fd, const uint8_t *rawDesc, size_t rawLen) {
    DacControlTarget target;
    std::vector<uint8_t> fallbackDesc;
    if (rawDesc == nullptr || rawLen == 0) {
        fallbackDesc = read_descriptors_from_fd(fd);
        rawDesc = fallbackDesc.data();
        rawLen = fallbackDesc.size();
    }

    uint8_t activeCfg = 0;
    int cfgErr = 0;
    int rCfg = usb_control_transfer(fd, REQ_STD_DEV_IN, REQ_GET_CONFIGURATION,
                                    0, 0, &activeCfg, 1, cfgErr);
    if (rCfg == 1 && activeCfg > 0) {
        target.activeConfigValue = activeCfg;
    }

    struct CfgSlice {
        uint8_t cfgVal;
        size_t offset;
        size_t length;
    };
    std::vector<CfgSlice> configs;

    size_t pos = 0;
    while (pos + 2 <= rawLen) {
        uint8_t bLen = rawDesc[pos];
        uint8_t bType = rawDesc[pos + 1];
        if (bLen < 2 || pos + bLen > rawLen) break;

        if (bType == USB_DT_CONFIG && bLen >= 9) {
            uint16_t wTotalLength = read_le16(rawDesc + pos + 2);
            uint8_t bConfigVal = rawDesc[pos + 5];
            size_t blockLen = std::min<size_t>(wTotalLength, rawLen - pos);
            if (blockLen >= bLen) {
                configs.push_back({bConfigVal, pos, blockLen});
                pos += blockLen;
                continue;
            }
        }
        pos += bLen;
    }

    const CfgSlice *selected = nullptr;
    if (target.activeConfigValue > 0) {
        for (const auto &c : configs) {
            if (c.cfgVal == target.activeConfigValue) {
                selected = &c;
                break;
            }
        }
    }
    if (selected == nullptr && !configs.empty()) {
        selected = &configs.front();
    }

    if (selected != nullptr) {
        parse_config_block(rawDesc + selected->offset, selected->length, target);
    } else {
        target.allAudioInterfaces = {0};
        target.uacLabel = "UAC (fallback)";
    }

    std::ostringstream tr;
    tr << "activeCfg=" << target.activeConfigValue << " ";
    for (size_t i = 0; i < configs.size(); ++i) {
        if (i > 0) tr << " ";
        tr << summarize_config_block(configs[i].cfgVal, rawDesc + configs[i].offset, configs[i].length);
    }
    tr << " -> proto=0x" << std::hex << static_cast<int>(target.protocol) << std::dec
       << " acIF=" << target.acInterfaceNum
       << " fu=" << static_cast<int>(target.featureUnitId);
    target.trace = tr.str();
    LOGI("Discovered DAC: %s (%s)", target.uacLabel.c_str(), target.trace.c_str());

    return target;
}

bool query_volume_range(int fd, const DacControlTarget &target, uint8_t reqIn, uint8_t channel,
                        int16_t &minQ8, int16_t &maxQ8, int16_t &resQ8) {
    uint16_t wValue = static_cast<uint16_t>((FU_VOLUME_CONTROL << 8) | channel);
    uint16_t wIndex = static_cast<uint16_t>((target.featureUnitId << 8) | (target.acInterfaceNum & 0xFF));
    int err = 0;

    if (target.protocol == UAC_PROTO_1) {
        uint8_t bMin[2] = {0}, bMax[2] = {0}, bRes[2] = {0};
        int rMin = usb_control_transfer(fd, reqIn, UAC1_GET_MIN, wValue, wIndex, bMin, 2, err);
        int rMax = usb_control_transfer(fd, reqIn, UAC1_GET_MAX, wValue, wIndex, bMax, 2, err);
        int rRes = usb_control_transfer(fd, reqIn, UAC1_GET_RES, wValue, wIndex, bRes, 2, err);
        if (rMin == 2 && rMax == 2) {
            minQ8 = read_le16_signed(bMin);
            maxQ8 = read_le16_signed(bMax);
            resQ8 = (rRes == 2) ? read_le16_signed(bRes) : 128;
            if (resQ8 <= 0) resQ8 = 128;
            return minQ8 <= maxQ8;
        }
        return false;
    }

    uint8_t buf[64] = {0};
    int r = usb_control_transfer(fd, reqIn, UAC2_CS_RANGE, wValue, wIndex, buf, sizeof(buf), err);
    if (r >= 8) {
        uint16_t numSubRanges = read_le16(buf);
        if (numSubRanges >= 1) {
            int16_t lowestMin = read_le16_signed(buf + 2);
            int16_t highestMax = read_le16_signed(buf + 4);
            int16_t stepRes = read_le16_signed(buf + 6);
            int maxPossible = std::min<int>(numSubRanges, (r - 2) / 6);
            for (int i = 1; i < maxPossible; ++i) {
                int offset = 2 + i * 6;
                int16_t subMin = read_le16_signed(buf + offset);
                int16_t subMax = read_le16_signed(buf + offset + 2);
                if (subMin < lowestMin) lowestMin = subMin;
                if (subMax > highestMax) highestMax = subMax;
            }
            minQ8 = lowestMin;
            maxQ8 = highestMax;
            resQ8 = stepRes > 0 ? stepRes : 128;
            return minQ8 <= maxQ8;
        }
    }
    return false;
}

bool query_current_volume(int fd, const DacControlTarget &target, uint8_t reqIn, uint8_t channel, int16_t &curQ8) {
    uint16_t wValue = static_cast<uint16_t>((FU_VOLUME_CONTROL << 8) | channel);
    uint16_t wIndex = static_cast<uint16_t>((target.featureUnitId << 8) | (target.acInterfaceNum & 0xFF));
    uint8_t req = (target.protocol == UAC_PROTO_1) ? UAC1_GET_CUR : UAC2_CS_CUR;
    uint8_t buf[2] = {0};
    int err = 0;
    int r = usb_control_transfer(fd, reqIn, req, wValue, wIndex, buf, 2, err);
    if (r == 2) {
        curQ8 = read_le16_signed(buf);
        return true;
    }
    return false;
}

int send_volume_set(int fd, const DacControlTarget &target, uint8_t reqOut,
                    uint8_t channel, int16_t volumeQ8, int &errOut) {
    uint16_t wValue = static_cast<uint16_t>((FU_VOLUME_CONTROL << 8) | channel);
    uint16_t wIndex = static_cast<uint16_t>((target.featureUnitId << 8) | (target.acInterfaceNum & 0xFF));
    uint8_t req = (target.protocol == UAC_PROTO_1) ? UAC1_SET_CUR : UAC2_CS_CUR;
    uint8_t data[2] = {
        static_cast<uint8_t>(volumeQ8 & 0xFF),
        static_cast<uint8_t>((static_cast<uint16_t>(volumeQ8) >> 8) & 0xFF)
    };
    return usb_control_transfer(fd, reqOut, req, wValue, wIndex, data, 2, errOut);
}

bool try_unmute(int fd, const DacControlTarget &target, uint8_t reqOut) {
    uint16_t wIndex = static_cast<uint16_t>((target.featureUnitId << 8) | (target.acInterfaceNum & 0xFF));
    uint8_t req = (target.protocol == UAC_PROTO_1) ? UAC1_SET_CUR : UAC2_CS_CUR;
    bool any = false;
    for (uint8_t ch : {uint8_t(0), uint8_t(1), uint8_t(2)}) {
        uint16_t wValue = static_cast<uint16_t>((FU_MUTE_CONTROL << 8) | ch);
        uint8_t unmute = 0;
        int err = 0;
        if (usb_control_transfer(fd, reqOut, req, wValue, wIndex, &unmute, 1, err) == 1) {
            any = true;
        }
    }
    return any;
}

void detach_and_claim(int fd, const DacControlTarget &target, int &rClaimOut, std::ostringstream &diag) {
    for (int ifno : target.allAudioInterfaces) {
        struct usbdevfs_ioctl cmd{};
        cmd.ifno = ifno;
        cmd.ioctl_code = USBDEVFS_DISCONNECT;
        cmd.data = nullptr;
        int rDet = ioctl(fd, USBDEVFS_IOCTL, &cmd);
        int eDet = (rDet < 0) ? errno : 0;
        diag << "; det(" << ifno << ")=" << rDet << "(e=" << eDet << ")";
    }
    unsigned int acIf = static_cast<unsigned int>(target.acInterfaceNum);
    rClaimOut = ioctl(fd, USBDEVFS_CLAIMINTERFACE, &acIf);
    int eClaim = (rClaimOut < 0) ? errno : 0;
    diag << "; claim(" << acIf << ")=" << rClaimOut << "(e=" << eClaim << ")";
}

void release_and_reattach(int fd, const DacControlTarget &target, int rClaim,
                          bool useUsbReset, std::ostringstream &diag) {
    unsigned int acIf = static_cast<unsigned int>(target.acInterfaceNum);
    if (rClaim == 0) {
        int rRel = ioctl(fd, USBDEVFS_RELEASEINTERFACE, &acIf);
        diag << "; rel=" << rRel;
    }

    if (useUsbReset) {
        int rRst = ioctl(fd, USBDEVFS_RESET, nullptr);
        int eRst = (rRst < 0) ? errno : 0;
        diag << "; reset=" << rRst << "(e=" << eRst << ")";

        usleep(350000);

        struct usbdevfs_getdriver drv{};
        drv.interface = acIf;
        if (ioctl(fd, USBDEVFS_GETDRIVER, &drv) < 0 && errno == ENODATA) {
            struct usbdevfs_ioctl connCmd{};
            connCmd.ifno = target.acInterfaceNum;
            connCmd.ioctl_code = USBDEVFS_CONNECT;
            connCmd.data = nullptr;
            int rConn = ioctl(fd, USBDEVFS_IOCTL, &connCmd);
            int eConn = (rConn < 0) ? errno : 0;
            diag << "; postRstConn(" << target.acInterfaceNum << ")=" << rConn << "(e=" << eConn << ")";
        }
    } else {
        // Give Android's UsbAlsaManager / AudioFlinger enough time to process ALSA card removal
        // before snd-usb-audio re-probes and creates the replacement card.
        usleep(350000);

        struct usbdevfs_ioctl connCmd{};
        connCmd.ifno = target.acInterfaceNum;
        connCmd.ioctl_code = USBDEVFS_CONNECT;
        connCmd.data = nullptr;
        int rConn = ioctl(fd, USBDEVFS_IOCTL, &connCmd);
        int eConn = (rConn < 0) ? errno : 0;
        diag << "; conn(" << target.acInterfaceNum << ")=" << rConn << "(e=" << eConn << ")";

        if (rConn < 0 && eConn != EBUSY) {
            int rRst = ioctl(fd, USBDEVFS_RESET, nullptr);
            diag << "; fallbackReset=" << rRst;
        }
    }

    // Ensure every audio interface has a kernel driver bound and log final driver state
    for (int ifno : target.allAudioInterfaces) {
        struct usbdevfs_getdriver drv{};
        drv.interface = static_cast<unsigned int>(ifno);
        int rGet = ioctl(fd, USBDEVFS_GETDRIVER, &drv);
        if (rGet == 0) {
            diag << "; drv" << ifno << "=" << drv.driver;
        } else if (errno == ENODATA) {
            struct usbdevfs_ioctl subCmd{};
            subCmd.ifno = ifno;
            subCmd.ioctl_code = USBDEVFS_CONNECT;
            subCmd.data = nullptr;
            int rSub = ioctl(fd, USBDEVFS_IOCTL, &subCmd);
            diag << "; conn(" << ifno << ")=" << rSub;
            std::memset(&drv, 0, sizeof(drv));
            drv.interface = static_cast<unsigned int>(ifno);
            if (ioctl(fd, USBDEVFS_GETDRIVER, &drv) == 0) {
                diag << "; drv" << ifno << "=" << drv.driver;
            } else {
                diag << "; drv" << ifno << "=none(" << errno << ")";
            }
        } else {
            diag << "; drv" << ifno << "=err(" << errno << ")";
        }
    }
}

std::vector<uint8_t> get_raw_bytes(JNIEnv *env, jbyteArray rawDescriptors) {
    std::vector<uint8_t> rawBuf;
    if (rawDescriptors != nullptr) {
        jsize len = env->GetArrayLength(rawDescriptors);
        if (len > 0) {
            rawBuf.resize(static_cast<size_t>(len));
            env->GetByteArrayRegion(rawDescriptors, 0, len, reinterpret_cast<jbyte *>(rawBuf.data()));
        }
    }
    return rawBuf;
}

} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_libusbAndroidTest_MainActivity_inspectNativeDevice(
        JNIEnv *env,
        jobject /* this */,
        jint fileDescriptor,
        jbyteArray rawDescriptors) {
    if (fileDescriptor < 0) {
        return env->NewStringUTF("ERR|Invalid USB file descriptor");
    }

    std::vector<uint8_t> rawBuf = get_raw_bytes(env, rawDescriptors);
    DacControlTarget target = discover_dac_target(fileDescriptor, rawBuf.data(), rawBuf.size());

    // Try non-intrusive direct GET_CUR (0xA0 Device, then 0xA3 Other) without detaching snd-usb-audio
    int16_t curQ8 = 0;
    bool gotDirect = false;
    uint8_t probeCh = target.channels.empty() ? 1 : target.channels.front();
    const char *directSrc = "none";
    if (query_current_volume(fileDescriptor, target, REQ_CLASS_DEV_IN, probeCh, curQ8)
        || (probeCh != 0 && query_current_volume(fileDescriptor, target, REQ_CLASS_DEV_IN, 0, curQ8))) {
        gotDirect = true;
        directSrc = "0xA0";
    } else if (query_current_volume(fileDescriptor, target, REQ_CLASS_OTHER_IN, probeCh, curQ8)
               || (probeCh != 0 && query_current_volume(fileDescriptor, target, REQ_CLASS_OTHER_IN, 0, curQ8))) {
        gotDirect = true;
        directSrc = "0xA3";
    }

    std::ostringstream oss;
    oss << "OK|" << target.uacLabel
        << "|FU " << static_cast<int>(target.featureUnitId) << " / IF " << target.acInterfaceNum
        << "|" << (gotDirect ? 1 : 0)
        << "|" << curQ8
        << "|" << target.trace << "; direct=" << directSrc << "; alsa=" << read_alsa_snapshot();
    return env->NewStringUTF(oss.str().c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_libusbAndroidTest_MainActivity_readNativeVolume(
        JNIEnv *env,
        jobject /* this */,
        jint fileDescriptor,
        jbyteArray rawDescriptors,
        jboolean useUsbReset) {
    if (fileDescriptor < 0) {
        return env->NewStringUTF("ERR|Invalid USB file descriptor");
    }

    std::vector<uint8_t> rawBuf = get_raw_bytes(env, rawDescriptors);
    DacControlTarget target = discover_dac_target(fileDescriptor, rawBuf.data(), rawBuf.size());
    std::ostringstream diag;
    diag << target.trace;

    int16_t curCh1 = 0, curCh2 = 0, curCh0 = 0;
    bool got1 = query_current_volume(fileDescriptor, target, REQ_CLASS_DEV_IN, 1, curCh1);
    bool got2 = query_current_volume(fileDescriptor, target, REQ_CLASS_DEV_IN, 2, curCh2);
    bool got0 = query_current_volume(fileDescriptor, target, REQ_CLASS_DEV_IN, 0, curCh0);
    bool usedDirect = (got1 || got2 || got0);

    if (!usedDirect) {
        got1 = query_current_volume(fileDescriptor, target, REQ_CLASS_OTHER_IN, 1, curCh1);
        got2 = query_current_volume(fileDescriptor, target, REQ_CLASS_OTHER_IN, 2, curCh2);
        got0 = query_current_volume(fileDescriptor, target, REQ_CLASS_OTHER_IN, 0, curCh0);
        usedDirect = (got1 || got2 || got0);
    }

    if (!usedDirect) {
        diag << "; alsaPre=" << read_alsa_snapshot();
        int rClaim = -1;
        detach_and_claim(fileDescriptor, target, rClaim, diag);
        got1 = query_current_volume(fileDescriptor, target, REQ_CLASS_IFACE_IN, 1, curCh1);
        got2 = query_current_volume(fileDescriptor, target, REQ_CLASS_IFACE_IN, 2, curCh2);
        got0 = query_current_volume(fileDescriptor, target, REQ_CLASS_IFACE_IN, 0, curCh0);
        release_and_reattach(fileDescriptor, target, rClaim, useUsbReset == JNI_TRUE, diag);
        diag << "; alsaPost=" << read_alsa_snapshot();
    }

    diag << "; mode=" << (usedDirect ? "direct" : (useUsbReset == JNI_TRUE ? "reset" : "detach"))
         << " ch1=" << (got1 ? std::to_string(curCh1) : "n/a")
         << " ch2=" << (got2 ? std::to_string(curCh2) : "n/a")
         << " ch0=" << (got0 ? std::to_string(curCh0) : "n/a");

    if (!got1 && !got2 && !got0) {
        return env->NewStringUTF((std::string("ERR|Could not read volume|") + diag.str()).c_str());
    }

    int16_t shown = got1 ? curCh1 : (got2 ? curCh2 : curCh0);
    std::ostringstream oss;
    oss << "OK|" << shown << "|" << (usedDirect ? "direct" : (useUsbReset == JNI_TRUE ? "reset" : "detach"))
        << "|" << target.uacLabel << "|" << diag.str();
    return env->NewStringUTF(oss.str().c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_libusbAndroidTest_MainActivity_applyNativeVolume(
        JNIEnv *env,
        jobject /* this */,
        jint fileDescriptor,
        jbyteArray rawDescriptors,
        jint targetVolumeQ8,
        jboolean useUsbReset) {
    if (fileDescriptor < 0) {
        return env->NewStringUTF("ERR|Invalid USB file descriptor");
    }

    std::vector<uint8_t> rawBuf = get_raw_bytes(env, rawDescriptors);
    DacControlTarget target = discover_dac_target(fileDescriptor, rawBuf.data(), rawBuf.size());
    std::ostringstream diag;
    diag << target.trace;

    uint8_t probeCh = target.channels.empty() ? 1 : target.channels.front();
    int16_t hwMin = -15360;
    int16_t hwMax = 0;
    int16_t hwRes = 128;
    bool hasRange = false;
    int16_t beforeQ8 = 0;
    bool hasBefore = false;

    bool directOk = false;
    uint8_t reqIn = REQ_CLASS_DEV_IN;
    uint8_t reqOut = REQ_CLASS_DEV_OUT;
    int rClaim = -1;
    bool detached = false;

    int16_t directBefore = 0;
    if (query_current_volume(fileDescriptor, target, REQ_CLASS_DEV_IN, probeCh, directBefore)) {
        hasBefore = true;
        beforeQ8 = directBefore;
        directOk = true;
        diag << "; mode=direct(0xA0) before=" << beforeQ8;
    } else if (query_current_volume(fileDescriptor, target, REQ_CLASS_OTHER_IN, probeCh, directBefore)) {
        reqIn = REQ_CLASS_OTHER_IN;
        reqOut = REQ_CLASS_OTHER_OUT;
        hasBefore = true;
        beforeQ8 = directBefore;
        directOk = true;
        diag << "; mode=direct(0xA3) before=" << beforeQ8;
    } else {
        reqIn = REQ_CLASS_IFACE_IN;
        reqOut = REQ_CLASS_IFACE_OUT;
        detached = true;
        diag << "; alsaPre=" << read_alsa_snapshot();
        diag << "; mode=" << (useUsbReset == JNI_TRUE ? "reset" : "detach");
        detach_and_claim(fileDescriptor, target, rClaim, diag);

        int16_t b1 = 0, b2 = 0, b0 = 0;
        bool g1 = query_current_volume(fileDescriptor, target, reqIn, 1, b1);
        bool g2 = query_current_volume(fileDescriptor, target, reqIn, 2, b2);
        bool g0 = query_current_volume(fileDescriptor, target, reqIn, 0, b0);
        if (g1 || g2 || g0) {
            hasBefore = true;
            beforeQ8 = g1 ? b1 : (g2 ? b2 : b0);
        }
        diag << "; before(ch1=" << (g1 ? std::to_string(b1) : "n/a")
             << ",ch2=" << (g2 ? std::to_string(b2) : "n/a")
             << ",ch0=" << (g0 ? std::to_string(b0) : "n/a") << ")";
    }

    if (query_volume_range(fileDescriptor, target, reqIn, probeCh, hwMin, hwMax, hwRes)) {
        hasRange = true;
    } else if (probeCh != 0 && query_volume_range(fileDescriptor, target, reqIn, 0, hwMin, hwMax, hwRes)) {
        hasRange = true;
    }
    diag << "; rng=" << (hasRange ? 1 : 0) << "[" << hwMin << "," << hwMax << "," << hwRes << "]";

    int clampedInt = std::max<int>(-32768, std::min<int>(32767, targetVolumeQ8));
    int16_t desiredQ8 = static_cast<int16_t>(clampedInt);

    auto writeAllChannels = [&](uint8_t outType, int &okCount, int &lastErr, uint8_t &firstCh) {
        okCount = 0;
        lastErr = 0;
        for (uint8_t ch : target.channels) {
            int err = 0;
            int res = send_volume_set(fileDescriptor, target, outType, ch, desiredQ8, err);
            diag << "; set(0x" << std::hex << static_cast<int>(outType) << std::dec
                 << ",ch" << static_cast<int>(ch) << ")=" << res << "(e=" << err << ")";
            if (res >= 0) {
                if (okCount == 0) firstCh = ch;
                ++okCount;
            } else {
                lastErr = err;
            }
        }
        if (okCount == 0) {
            int err = 0;
            int res = send_volume_set(fileDescriptor, target, outType, 0, desiredQ8, err);
            diag << "; set(0x" << std::hex << static_cast<int>(outType) << std::dec
                 << ",ch0)=" << res << "(e=" << err << ")";
            if (res >= 0) {
                firstCh = 0;
                ++okCount;
            } else {
                lastErr = err;
            }
        }
    };

    int successCount = 0;
    int lastErrno = 0;
    uint8_t firstSucceededCh = 1;
    writeAllChannels(reqOut, successCount, lastErrno, firstSucceededCh);

    if (successCount == 0 && directOk && !detached) {
        reqIn = REQ_CLASS_IFACE_IN;
        reqOut = REQ_CLASS_IFACE_OUT;
        detached = true;
        diag << "; directWriteFailed->detach; alsaPre=" << read_alsa_snapshot();
        detach_and_claim(fileDescriptor, target, rClaim, diag);
        writeAllChannels(reqOut, successCount, lastErrno, firstSucceededCh);
    }

    if (successCount > 0) {
        try_unmute(fileDescriptor, target, reqOut);
    }

    int16_t verifiedQ8 = desiredQ8;
    bool hasReadback = false;
    if (successCount > 0) {
        hasReadback = query_current_volume(fileDescriptor, target, reqIn, firstSucceededCh, verifiedQ8);
        diag << "; after=" << (hasReadback ? 1 : 0) << "(" << verifiedQ8 << ")";
    }

    if (detached) {
        release_and_reattach(fileDescriptor, target, rClaim, useUsbReset == JNI_TRUE, diag);
        diag << "; alsaPost=" << read_alsa_snapshot();
    }

    LOGI("Apply result: success=%d, %s", successCount, diag.str().c_str());

    if (successCount == 0) {
        std::ostringstream err;
        err << "ERR|USB control transfer failed (errno=" << lastErrno
            << " " << std::strerror(lastErrno) << ") on " << target.uacLabel
            << "|" << diag.str();
        return env->NewStringUTF(err.str().c_str());
    }

    std::string modeStr = !detached ? "direct" : (useUsbReset == JNI_TRUE ? "reset" : "detach");
    std::ostringstream oss;
    oss << "OK|" << desiredQ8
        << "|" << (hasReadback ? verifiedQ8 : desiredQ8)
        << "|" << (hasReadback ? 1 : 0)
        << "|" << hwMin
        << "|" << hwMax
        << "|" << hwRes
        << "|" << target.uacLabel
        << "|" << (hasBefore ? 1 : 0)
        << "|" << beforeQ8
        << "|" << modeStr
        << "|" << diag.str();
    return env->NewStringUTF(oss.str().c_str());
}
