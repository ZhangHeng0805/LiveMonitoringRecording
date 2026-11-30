package cn.zhangheng.record.activation;

import com.zhangheng.util.ThrowableUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Formatter;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 设备唯一标识采集。
 *
 * <p>新版标识（getDeviceUniqueId）按平台分层采集，只使用不随网络切换变化的稳定信息：
 * Windows：MachineGuid、BIOS UUID、主板序列号、CPU ProcessorId；
 * Linux/Unix：machine-id、DMI product_uuid / board_serial / product_serial、CPU Serial、根磁盘序列号、hostid；
 * macOS：IOPlatformUUID、IOPlatformSerialNumber、启动卷 UUID。
 * 首选指纹缺失时才逐级使用备用指纹，最后才退回物理网卡 MAC 和本地持久化安装 ID。</p>
 *
 * <p>旧版标识（getLegacyDeviceUniqueId）保留原算法（主板 + CPU + 网卡 MAC），
 * 但会把当前所有网卡（含隐藏的 Wi-Fi Direct）都作为候选，优先选出与现有激活文件匹配的旧 ID，
 * 仅用于兼容升级前已签发的激活码/操作秘钥，不再作为主标识。</p>
 */
public class DeviceInfoCollector {
    private static final Logger log = LoggerFactory.getLogger(DeviceInfoCollector.class);

    /** 外部命令超时，避免 wmic/reg 卡住拖慢启动 */
    private static final long COMMAND_TIMEOUT_SEC = 3L;

    private static volatile String cachedDeviceId;
    private static volatile String cachedLegacyDeviceId;
    // 硬件信息只读一次，稳定 ID 与旧版 ID 共用，避免重复启动 wmic 拖慢启动
    private static volatile String cachedMachineGuid;
    private static volatile String cachedBiosUuid;
    private static volatile String cachedMotherboardSerial;
    private static volatile String cachedCpuInfo;
    private static volatile String cachedUnixMachineId;
    private static volatile List<String> cachedAllMacAddresses;
    private static volatile boolean allMacAddressesLoaded;
    private static volatile String cachedMacIoreg;

    /**
     * 获取设备的稳定唯一标识（网络切换、网卡启停都不会变化）
     *
     * @return 32 位小写 MD5
     */
    public String getDeviceUniqueId() {
        String cached = cachedDeviceId;
        if (cached != null) return cached;
        synchronized (DeviceInfoCollector.class) {
            if (cachedDeviceId == null) {
                cachedDeviceId = buildStableDeviceId();
            }
            return cachedDeviceId;
        }
    }

    /**
     * 旧版设备标识：主板序列号 + CPU ProcessorId + 第一个枚举到的网卡 MAC。
     * 仅供升级兼容校验使用；网络环境变化时该值可能改变，不要用于新签发。
     */
    public String getLegacyDeviceUniqueId() {
        String cached = cachedLegacyDeviceId;
        if (cached != null) return cached;
        synchronized (DeviceInfoCollector.class) {
            if (cachedLegacyDeviceId == null) {
                cachedLegacyDeviceId = buildLegacyDeviceId();
            }
            return cachedLegacyDeviceId;
        }
    }

    private String buildStableDeviceId() {
        try {
            String os = osFamily();
            String strong = buildPrimaryFingerprint(os);
            if (strong == null) {
                strong = buildSecondaryFingerprint(os);
            }

            String source;
            String sourceDesc;
            if (strong != null) {
                source = "v2|" + strong;
                sourceDesc = "硬件信息";
            } else {
                // 极端环境：没有任何稳定硬件信息，才退回物理网卡（排序后取，避免枚举顺序影响）
                String macs = joinNonEmpty(",", getPhysicalMacAddresses().toArray(new String[0]));
                if (macs != null) {
                    source = "v2|PHY_MAC=" + macs;
                    sourceDesc = "物理网卡 MAC";
                } else {
                    source = "v2|FALLBACK=" + loadOrCreateFallbackId();
                    sourceDesc = "本地安装 ID";
                }
            }
            log.info("设备标识已生成，平台 {}，采集来源：{}", os, sourceDesc);
            return generateMD5Hash(source);
        } catch (Exception e) {
            log.error("获取设备唯一标识失败：{}", ThrowableUtil.getAllCauseMessage(e), e);
            // 兜底：持久化安装 ID，至少保证同一台机器重启后不变
            return generateMD5HashSafe("v2|FALLBACK=" + loadOrCreateFallbackId());
        }
    }

    /**
     * 首选指纹：各平台优先使用系统/硬件自带的稳定 ID。
     * Windows 保持原有组合（MachineGuid + BIOS UUID + 主板 + CPU），升级后 ID 不变。
     */
    private String buildPrimaryFingerprint(String os) {
        if ("windows".equals(os)) {
            String machineGuid = clean(getWindowsMachineGuid());
            String biosUuid = clean(getBiosUuid());
            String boardSerial = clean(getMotherboardSerial());
            String cpuId = clean(getCPUInfo());
            String machineId = clean(getUnixMachineId());
            return joinNonEmpty("|",
                    machineGuid == null ? null : "MG=" + machineGuid,
                    biosUuid == null ? null : "BIOS=" + biosUuid,
                    boardSerial == null ? null : "BOARD=" + boardSerial,
                    cpuId == null ? null : "CPU=" + cpuId,
                    machineId == null ? null : "MID=" + machineId);
        }

        if ("linux".equals(os) || "unix".equals(os)) {
            String machineId = clean(getUnixMachineId());
            if (machineId != null) return "MID=" + machineId;
            String dmiUuid = clean(readFirstLine("/sys/class/dmi/id/product_uuid"));
            if (dmiUuid != null) return "DMI_UUID=" + dmiUuid;
            String boardSerial = clean(readFirstLine("/sys/class/dmi/id/board_serial"));
            if (boardSerial != null) return "DMI_BOARD=" + boardSerial;
            String productSerial = clean(readFirstLine("/sys/class/dmi/id/product_serial"));
            if (productSerial != null) return "DMI_PRODUCT=" + productSerial;
            return null;
        }

        if ("macos".equals(os)) {
            String platformUuid = clean(getMacPlatformUuid());
            if (platformUuid != null) return "MAC_UUID=" + platformUuid;
            String serial = clean(getMacSerialNumber());
            if (serial != null) return "MAC_SERIAL=" + serial;
            return null;
        }
        return null;
    }

    /**
     * 备用指纹：首选指纹缺失时，再补充磁盘、卷、CPU、DMI 等硬件序列号。
     * 这些信号只作为兜底，不参与正常机器的 ID，避免换硬盘/格式化把已有 ID 改掉。
     */
    private String buildSecondaryFingerprint(String os) {
        if ("windows".equals(os)) {
            String volume = clean(getSystemVolumeSerial());
            if (volume != null) return "VOLUME=" + volume;
            String disk = clean(getDiskSerial());
            if (disk != null) return "DISK=" + disk;
            String biosSerial = clean(getBiosSerial());
            if (biosSerial != null) return "BIOS_SERIAL=" + biosSerial;
            String chassis = clean(getChassisSerial());
            if (chassis != null) return "CHASSIS=" + chassis;
            return null;
        }

        if ("linux".equals(os) || "unix".equals(os)) {
            String androidSerial = clean(getAndroidSerial());
            if (androidSerial != null) return "ANDROID_SERIAL=" + androidSerial;
            String cpuSerial = clean(getLinuxCpuSerial());
            if (cpuSerial != null) return "CPU_SERIAL=" + cpuSerial;
            String chassis = clean(readFirstLine("/sys/class/dmi/id/chassis_serial"));
            if (chassis != null) return "DMI_CHASSIS=" + chassis;
            String productAsset = clean(readFirstLine("/sys/class/dmi/id/product_asset_tag"));
            if (productAsset != null) return "DMI_ASSET=" + productAsset;
            String diskSerial = clean(getLinuxRootDiskSerial());
            if (diskSerial != null) return "ROOT_DISK=" + diskSerial;
            String hostId = clean(readFirstLine("/etc/hostid"));
            if (hostId != null) return "HOSTID=" + hostId;
            return null;
        }

        if ("macos".equals(os)) {
            String volumeUuid = clean(getMacBootVolumeUuid());
            if (volumeUuid != null) return "MAC_VOLUME=" + volumeUuid;
            return null;
        }
        return null;
    }

    private String buildLegacyDeviceId() {
        try {
            StringBuilder deviceInfo = new StringBuilder();
            String motherboardSerial = getMotherboardSerial();
            if (motherboardSerial != null) deviceInfo.append(motherboardSerial);
            String cpuInfo = getCPUInfo();
            if (cpuInfo != null) deviceInfo.append("-").append(cpuInfo);
            String base = deviceInfo.toString();

            // 旧算法只取“枚举到的第一个网卡”，网卡顺序变化后同一台机器会算出不同 ID。
            // 这里把当前所有网卡都作为候选，优先选出与现有激活文件匹配的那个旧 ID。
            String licensedId = readLicensedDeviceId();
            if (licensedId != null) {
                // 先用 Java 可见的网卡和由物理网卡推导的 Wi-Fi Direct 虚拟网卡快速匹配
                List<String> visible = getVisibleMacAddresses();
                addDerivedVirtualMacs(visible);
                String matched = matchLegacy(base, licensedId, visible);
                if (matched != null) return matched;

                // 可见网卡都不匹配时，再用 wmic/PowerShell 补齐隐藏网卡（这一步较慢）
                String allMatched = matchLegacy(base, licensedId, getAllMacAddresses());
                if (allMatched != null) return allMatched;
                log.warn("现有激活文件的设备 ID 与当前网卡组合均不匹配");
            }

            String macAddress = getLegacyFirstMac();
            if (macAddress != null) deviceInfo.append("-").append(macAddress);
            return generateMD5Hash(deviceInfo.toString());
        } catch (Exception e) {
            log.error("获取旧版设备标识失败：{}", ThrowableUtil.getAllCauseMessage(e), e);
            return null;
        }
    }

    private String generateMD5HashSafe(String input) {
        try {
            return generateMD5Hash(input);
        } catch (NoSuchAlgorithmException e) {
            return null;
        }
    }

    // ==================== Windows / Linux 稳定标识 ====================

    /**
     * Windows 安装时生成的 MachineGuid（注册表），与网卡、网络状态无关
     */
    private String getWindowsMachineGuid() {
        String cached = cachedMachineGuid;
        if (cached != null) return cached;
        String output = exec("reg", "query", "HKLM\\SOFTWARE\\Microsoft\\Cryptography", "/v", "MachineGuid");
        if (output != null) {
            for (String line : output.split("\\R")) {
                String text = line.trim();
                if (!text.contains("MachineGuid")) continue;
                String[] parts = text.split("\\s+");
                if (parts.length >= 3) {
                    cachedMachineGuid = parts[parts.length - 1].trim();
                    return cachedMachineGuid;
                }
            }
        }
        return null;
    }

    private String getBiosUuid() {
        String cached = cachedBiosUuid;
        if (cached != null) return cached;
        String value = firstWmicValue("csproduct", "get", "uuid");
        if (value == null) {
            value = firstNonEmptyLine(exec("powershell", "-NoProfile", "-Command",
                    "(Get-CimInstance Win32_ComputerSystemProduct).UUID"));
        }
        cachedBiosUuid = value;
        return value;
    }

    private String getUnixMachineId() {
        String cached = cachedUnixMachineId;
        if (cached != null) return cached;
        for (String path : new String[]{"/etc/machine-id", "/var/lib/dbus/machine-id", "/etc/hostid"}) {
            String value = clean(readFirstLine(path));
            if (value != null) {
                cachedUnixMachineId = value;
                return value;
            }
        }
        return null;
    }

    private String osFamily() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) return "windows";
        if (os.contains("mac") || os.contains("darwin")) return "macos";
        if (os.contains("linux")) return "linux";
        return "unix";
    }

    private String readFirstLine(String path) {
        String text = readText(path, 4096);
        if (text == null) return null;
        for (String line : text.split("\\R")) {
            String value = line.trim();
            if (!value.isEmpty()) return value;
        }
        return null;
    }

    private String readText(String path, int maxBytes) {
        try {
            Path file = Paths.get(path);
            if (!Files.isReadable(file)) return null;
            if (Files.size(file) > maxBytes) {
                byte[] bytes = new byte[maxBytes];
                try (java.io.InputStream in = Files.newInputStream(file)) {
                    int read = in.read(bytes);
                    return read <= 0 ? null : new String(bytes, 0, read, StandardCharsets.UTF_8);
                }
            }
            return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    // ==================== 硬件序列号 ====================

    /**
     * 获取主板序列号
     */
    private String getMotherboardSerial() {
        String cached = cachedMotherboardSerial;
        if (cached != null) return cached;
        String value = firstWmicValue("baseboard", "get", "serialnumber");
        if (value == null) {
            value = firstNonEmptyLine(exec("powershell", "-NoProfile", "-Command",
                    "(Get-CimInstance Win32_BaseBoard).SerialNumber"));
        }
        cachedMotherboardSerial = value;
        return value;
    }

    /**
     * 获取 CPU ProcessorId
     */
    private String getCPUInfo() {
        String cached = cachedCpuInfo;
        if (cached != null) return cached;
        String value = firstWmicValue("cpu", "get", "processorid");
        if (value == null) {
            value = firstNonEmptyLine(exec("powershell", "-NoProfile", "-Command",
                    "(Get-CimInstance Win32_Processor | Select-Object -First 1).ProcessorId"));
        }
        cachedCpuInfo = value;
        return value;
    }

    private String getSystemVolumeSerial() {
        String output = exec("cmd", "/c", "vol", "C:");
        if (output != null) {
            Matcher matcher = Pattern.compile("([0-9A-F]{4}-[0-9A-F]{4})", Pattern.CASE_INSENSITIVE).matcher(output);
            if (matcher.find()) return matcher.group(1).toUpperCase(Locale.ROOT);
        }
        return null;
    }

    private String getDiskSerial() {
        String value = firstWmicValue("diskdrive", "get", "serialnumber");
        if (value != null) return value;
        return firstNonEmptyLine(exec("powershell", "-NoProfile", "-Command",
                "(Get-CimInstance Win32_DiskDrive | Select-Object -First 1).SerialNumber"));
    }

    private String getBiosSerial() {
        String value = firstWmicValue("bios", "get", "serialnumber");
        if (value != null) return value;
        return firstNonEmptyLine(exec("powershell", "-NoProfile", "-Command",
                "(Get-CimInstance Win32_BIOS).SerialNumber"));
    }

    private String getChassisSerial() {
        String value = firstWmicValue("systemenclosure", "get", "serialnumber");
        if (value != null) return value;
        return firstNonEmptyLine(exec("powershell", "-NoProfile", "-Command",
                "(Get-CimInstance Win32_SystemEnclosure | Select-Object -First 1).SerialNumber"));
    }

    // ==================== Android / Linux DMI / 磁盘 ====================

    private String getAndroidSerial() {
        String serial = clean(exec("getprop", "ro.serialno"));
        if (serial != null) return serial;
        serial = clean(exec("getprop", "ro.boot.serialno"));
        if (serial != null) return serial;
        return clean(exec("getprop", "ro.boot.product.hardware.sku"));
    }

    private String getLinuxCpuSerial() {
        String text = readText("/proc/cpuinfo", 64 * 1024);
        if (text == null) return null;
        for (String line : text.split("\\R")) {
            String[] parts = line.split(":", 2);
            if (parts.length == 2 && parts[0].trim().equalsIgnoreCase("serial")) {
                return parts[1].trim();
            }
        }
        return null;
    }

    /**
     * 根分区所在物理磁盘的序列号，仅作为机器 ID 的兜底信号
     */
    private String getLinuxRootDiskSerial() {
        String rootDevice = null;
        String mounts = readText("/proc/mounts", 16 * 1024);
        if (mounts != null) {
            for (String line : mounts.split("\\R")) {
                String[] fields = line.trim().split("\\s+");
                if (fields.length >= 2 && "/".equals(fields[1]) && fields[0].startsWith("/dev/")) {
                    rootDevice = fields[0];
                    break;
                }
            }
        }
        if (rootDevice == null) return null;

        String name = Paths.get(rootDevice).getFileName().toString();
        Matcher matcher = Pattern.compile("(nvme\\d+n\\d+|mmcblk\\d+)p\\d+").matcher(name);
        if (matcher.matches()) {
            name = matcher.group(1);
        } else if (!name.startsWith("nvme") && !name.startsWith("mmcblk")) {
            name = name.replaceAll("\\d+$", "");
        }

        for (String path : new String[]{
                "/sys/block/" + name + "/device/serial",
                "/sys/block/" + name + "/serial"}) {
            String serial = clean(readFirstLine(path));
            if (serial != null) return serial;
        }
        return null;
    }

    // ==================== macOS ====================

    private String getMacIoreg() {
        String cached = cachedMacIoreg;
        if (cached != null) return cached;
        cachedMacIoreg = exec("ioreg", "-rd1", "-c", "IOPlatformExpertDevice");
        return cachedMacIoreg;
    }

    private String getMacPlatformUuid() {
        return readIoregValue(getMacIoreg(), "IOPlatformUUID");
    }

    private String getMacSerialNumber() {
        return readIoregValue(getMacIoreg(), "IOPlatformSerialNumber");
    }

    private String readIoregValue(String output, String key) {
        if (output == null) return null;
        Pattern pattern = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*=\\s*\"([^\"]+)\"");
        Matcher matcher = pattern.matcher(output);
        return matcher.find() ? clean(matcher.group(1)) : null;
    }

    private String getMacBootVolumeUuid() {
        String output = exec("diskutil", "info", "/");
        if (output == null) return null;
        Matcher matcher = Pattern.compile("Volume UUID:\\s*([0-9A-Fa-f-]{8,})").matcher(output);
        return matcher.find() ? matcher.group(1) : null;
    }

    private String firstWmicValue(String... args) {
        String[] command = new String[args.length + 1];
        command[0] = "wmic";
        System.arraycopy(args, 0, command, 1, args.length);
        String output = exec(command);
        if (output == null) return null;
        String header = args[args.length - 1];
        for (String line : output.split("\\R")) {
            String text = line.trim();
            if (text.isEmpty()) continue;
            // WMIC 第一行是列名
            if (text.equalsIgnoreCase(header) || text.toLowerCase(Locale.ROOT).equals(header.toLowerCase(Locale.ROOT))) {
                continue;
            }
            String cleaned = clean(text);
            if (cleaned != null) return cleaned;
        }
        return null;
    }

    private String firstNonEmptyLine(String output) {
        if (output == null) return null;
        for (String line : output.split("\\R")) {
            String cleaned = clean(line);
            if (cleaned != null) return cleaned;
        }
        return null;
    }

    // ==================== MAC ====================

    /**
     * 当前所有网卡的 MAC（包含虚拟网卡），去重后返回。
     * 用于在旧算法“第一个网卡”顺序变化后，仍能反推出历史设备 ID。
     */
    private List<String> getAllMacAddresses() {
        if (allMacAddressesLoaded && cachedAllMacAddresses != null) {
            return cachedAllMacAddresses;
        }
        List<String> macs = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface ni = interfaces.nextElement();
                byte[] hardwareAddress = ni.getHardwareAddress();
                if (hardwareAddress == null || hardwareAddress.length == 0) continue;
                addMac(macs, formatMac(hardwareAddress));
            }
        } catch (SocketException e) {
            log.warn("读取网卡 MAC 失败：{}", ThrowableUtil.getAllCauseMessage(e));
        }

        // Java 可能枚举不到隐藏的虚拟网卡（如 Wi-Fi Direct），再用 wmic 补齐
        boolean wmicFound = false;
        String output = exec("wmic", "path", "Win32_NetworkAdapter",
                "where", "MACAddress is not null", "get", "MACAddress", "/value");
        if (output != null) {
            for (String line : output.split("\\R")) {
                String text = line.trim();
                if (text.startsWith("MACAddress=")) {
                    addMac(macs, normalizeMac(text.substring("MACAddress=".length())));
                    wmicFound = true;
                }
            }
        }

        // wmic 在新系统可能被禁用，只有它完全不可用时才用 PowerShell 兜底（避免每次启动多等数秒）
        if (!wmicFound) {
            String psOutput = exec("powershell", "-NoProfile", "-Command",
                    "(Get-CimInstance Win32_NetworkAdapter -ErrorAction SilentlyContinue | Where-Object { $_.MACAddress }).MACAddress");
            if (psOutput != null) {
                for (String line : psOutput.split("\\R")) {
                    addMac(macs, normalizeMac(line));
                }
            }
        }
        Collections.sort(macs);
        cachedAllMacAddresses = macs;
        allMacAddressesLoaded = true;
        return macs;
    }

    private String matchLegacy(String base, String licensedId, List<String> macs) throws NoSuchAlgorithmException {
        for (String mac : macs) {
            String candidate = generateMD5Hash(base + "-" + mac);
            if (licensedId.equalsIgnoreCase(candidate)) {
                log.info("旧版设备标识已与现有激活文件匹配（网卡 {}）", mac);
                return candidate;
            }
        }
        return null;
    }

    /**
     * Java 能直接枚举到的网卡 MAC（不启动外部命令，速度快）
     */
    private List<String> getVisibleMacAddresses() {
        List<String> macs = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface ni = interfaces.nextElement();
                byte[] hardwareAddress = ni.getHardwareAddress();
                if (hardwareAddress == null || hardwareAddress.length == 0) continue;
                addMac(macs, formatMac(hardwareAddress));
            }
        } catch (SocketException e) {
            log.warn("读取网卡 MAC 失败：{}", ThrowableUtil.getAllCauseMessage(e));
        }
        return macs;
    }

    /**
     * Wi-Fi Direct 等隐藏虚拟网卡通常由物理网卡 MAC 派生（首字节置本地管理位，常再 +2）。
     * 这样不用调用 wmic 就能覆盖大多数“旧算法命中隐藏网卡”的情况。
     */
    private void addDerivedVirtualMacs(List<String> macs) {
        int originalSize = macs.size();
        for (int i = 0; i < originalSize; i++) {
            String mac = macs.get(i);
            try {
                int first = Integer.parseInt(mac.substring(0, 2), 16);
                int local = first | 0x02;
                addMac(macs, String.format("%02X", local) + mac.substring(2));
                addMac(macs, String.format("%02X", (local + 2) % 256) + mac.substring(2));
            } catch (Exception ignored) {
            }
        }
    }

    private void addMac(List<String> macs, String mac) {
        if (mac != null && !macs.contains(mac)) {
            macs.add(mac);
        }
    }

    private String normalizeMac(String value) {
        if (value == null) return null;
        String mac = value.trim().replace('-', ':').toUpperCase(Locale.ROOT);
        if (!mac.matches("[0-9A-F]{2}(:[0-9A-F]{2}){5}")) return null;
        String compact = mac.replace(":", "");
        if (compact.matches("0{12}") || compact.matches("F{12}")) return null;
        return mac;
    }

    /**
     * 旧版算法：枚举到的第一个有硬件地址的网卡（包括虚拟网卡），保持与原实现一致
     */
    private String getLegacyFirstMac() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface ni = interfaces.nextElement();
                byte[] hardwareAddress = ni.getHardwareAddress();
                if (hardwareAddress != null && hardwareAddress.length > 0) {
                    return formatMac(hardwareAddress);
                }
            }
        } catch (SocketException e) {
            log.warn("读取旧版 MAC 失败：{}", ThrowableUtil.getAllCauseMessage(e));
        }
        return null;
    }

    /**
     * 物理网卡 MAC：过滤虚拟网卡/隧道/蓝牙等，按字符串排序后返回，避免枚举顺序变化
     */
    private List<String> getPhysicalMacAddresses() {
        List<String> macs = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface ni = interfaces.nextElement();
                if (isVirtualInterface(ni)) continue;
                byte[] hardwareAddress = ni.getHardwareAddress();
                if (hardwareAddress == null || hardwareAddress.length == 0) continue;
                String mac = formatMac(hardwareAddress);
                if (mac != null && !macs.contains(mac)) {
                    macs.add(mac);
                }
            }
        } catch (SocketException e) {
            log.warn("读取物理网卡 MAC 失败：{}", ThrowableUtil.getAllCauseMessage(e));
        }
        Collections.sort(macs);
        return macs;
    }

    private boolean isVirtualInterface(NetworkInterface ni) {
        try {
            if (ni.isLoopback() || ni.isPointToPoint() || ni.isVirtual()) return true;
        } catch (SocketException ignored) {
            // 个别网卡取不到属性时按名称继续判断
        }
        String name = ni.getName() == null ? "" : ni.getName().toLowerCase(Locale.ROOT);
        String display = ni.getDisplayName() == null ? "" : ni.getDisplayName().toLowerCase(Locale.ROOT);
        String[] virtualKeywords = {
                "virtual", "vmware", "virtualbox", "vbox", "hyper-v", "vethernet", "wsl",
                "docker", "tap", "tun", "wireguard", "zerotier", "tailscale", "vpn",
                "bluetooth", "wi-fi direct", "wifi direct", "loopback", "teredo", "isatap",
                "npcap", "pseudo", "miniport"
        };
        for (String keyword : virtualKeywords) {
            if (name.contains(keyword) || display.contains(keyword)) return true;
        }
        return false;
    }

    private String formatMac(byte[] hardwareAddress) {
        if (hardwareAddress == null || hardwareAddress.length == 0) return null;
        StringBuilder sb = new StringBuilder();
        for (byte b : hardwareAddress) {
            sb.append(String.format("%02X:", b));
        }
        if (sb.length() > 0) sb.deleteCharAt(sb.length() - 1);
        String mac = sb.toString();
        // 全 0 / 全 F 是占位地址
        String compact = mac.replace(":", "");
        if (compact.matches("0{12}") || compact.matches("F{12}")) return null;
        return mac;
    }

    // ==================== 工具方法 ====================

    private String exec(String... command) {
        Process process = null;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            process.getOutputStream().close();
            if (!process.waitFor(COMMAND_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                log.debug("命令执行超时：{}", String.join(" ", command));
                return null;
            }
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int read;
            while ((read = process.getInputStream().read(chunk)) != -1) {
                buffer.write(chunk, 0, read);
            }
            return decodeOutput(buffer.toByteArray());
        } catch (Exception e) {
            log.debug("命令执行失败：{}，{}", String.join(" ", command), ThrowableUtil.getAllCauseMessage(e));
            return null;
        } finally {
            if (process != null) process.destroy();
        }
    }

    /**
     * 命令输出编码不固定：reg/wmic 可能是 UTF-16LE，cmd 工具可能是 UTF-8 或 GBK。
     * 这里按 BOM、零字节分布和替换字符做一次自适应解码。
     */
    private String decodeOutput(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return "";
        if (bytes.length >= 2 && bytes[0] == (byte) 0xFF && bytes[1] == (byte) 0xFE) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
        }
        if (bytes.length >= 2 && bytes[0] == (byte) 0xFE && bytes[1] == (byte) 0xFF) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE);
        }
        int start = 0;
        if (bytes.length >= 3 && bytes[0] == (byte) 0xEF && bytes[1] == (byte) 0xBB && bytes[2] == (byte) 0xBF) {
            start = 3;
        }
        int oddZeroCount = 0;
        int oddPositions = 0;
        for (int i = start + 1; i < bytes.length; i += 2) {
            oddPositions++;
            if (bytes[i] == 0) oddZeroCount++;
        }
        if (oddPositions > 0 && oddZeroCount > oddPositions / 2) {
            return new String(bytes, start, bytes.length - start, StandardCharsets.UTF_16LE);
        }
        String text = new String(bytes, start, bytes.length - start, StandardCharsets.UTF_8);
        if (text.indexOf('\uFFFD') >= 0) {
            text = new String(bytes, start, bytes.length - start, Charset.forName("GB18030"));
        }
        return text;
    }

    /**
     * 过滤空值、厂商占位值（如 To be filled by O.E.M.、Default string、全 0/全 F）
     */
    private static String clean(String value) {
        if (value == null) return null;
        String text = value.replace('\u00A0', ' ').trim().replaceAll("\\s+", " ");
        if (text.isEmpty()) return null;
        String upper = text.toUpperCase(Locale.ROOT);
        if (upper.contains("TO BE FILLED")
                || upper.contains("DEFAULT STRING")
                || upper.contains("NOT SPECIFIED")
                || upper.contains("NOT APPLICABLE")
                || upper.contains("INVALID")
                || upper.contains("ERROR")
                || upper.contains("无效")
                || upper.contains("错误")
                || upper.equals("NONE")
                || upper.equals("UNKNOWN")
                || upper.equals("OEM")
                || upper.equals("0")
                || upper.matches("F{8,}(-F{4,}){0,}")
                || upper.matches("0{8,}(-0{4,}){0,}")) {
            return null;
        }
        return text;
    }

    private static String joinNonEmpty(String delimiter, String... values) {
        StringBuilder sb = new StringBuilder();
        for (String value : values) {
            if (value == null || value.isEmpty()) continue;
            if (sb.length() > 0) sb.append(delimiter);
            sb.append(value);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /**
     * 升级迁移：读取工作目录下默认激活文件，校验签名后取其中的设备 ID。
     * 仅用于从“旧算法可能枚举到的任一网卡 MAC”反推出旧 ID，不直接改变当前设备 ID。
     */
    private String readLicensedDeviceId() {
        try {
            Path license = Paths.get("xxxr-activation.lic");
            if (!Files.isRegularFile(license) || Files.size(license) > 1024 * 1024) return null;
            String raw = new String(Files.readAllBytes(license), StandardCharsets.UTF_8);
            String code = raw.replaceAll("[\\s\\u00A0\\u3000\\uFEFF]", "")
                    .replace('-', '+').replace('_', '/');
            int remainder = code.length() % 4;
            if (remainder == 1) return null;
            if (remainder == 2) code = code + "==";
            if (remainder == 3) code = code + "=";

            String json = new String(Base64.getDecoder().decode(code), StandardCharsets.UTF_8);
            JSONObject entries = JSONUtil.parseObj(json);
            String signature = entries.getStr("signature");
            ActivationInfo info = entries.get("data", ActivationInfo.class);
            if (signature == null || info == null || info.getDeviceUniqueId() == null) return null;
            if (!signature.equalsIgnoreCase(info.generateSignature())) {
                log.warn("激活文件签名校验失败，忽略其中的设备 ID");
                return null;
            }
            String id = info.getDeviceUniqueId().trim().toLowerCase(Locale.ROOT);
            if (!id.matches("[0-9a-f]{32}")) return null;
            return id;
        } catch (Exception e) {
            log.debug("读取激活文件中的设备 ID 失败：{}", ThrowableUtil.getAllCauseMessage(e));
            return null;
        }
    }

    /**
     * 极端环境下的兜底安装 ID：写入用户目录，删除后也能重新生成同一份
     */
    private String loadOrCreateFallbackId() {
        Path path = Paths.get(System.getProperty("user.home", "."), ".lmr-device-id");
        try {
            if (Files.isReadable(path)) {
                String saved = new String(Files.readAllBytes(path), StandardCharsets.UTF_8).trim();
                if (!saved.isEmpty()) return saved;
            }
            String id = UUID.randomUUID().toString();
            Files.write(path, id.getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            return id;
        } catch (Exception e) {
            log.warn("持久化兜底设备 ID 失败：{}", ThrowableUtil.getAllCauseMessage(e));
            return UUID.randomUUID().toString();
        }
    }

    /**
     * 生成 MD5 哈希值
     */
    private String generateMD5Hash(String input) throws NoSuchAlgorithmException {
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] hashBytes = md.digest(input.getBytes(StandardCharsets.UTF_8));

        try (Formatter formatter = new Formatter()) {
            for (byte b : hashBytes) {
                formatter.format("%02x", b);
            }
            return formatter.toString();
        }
    }
}
