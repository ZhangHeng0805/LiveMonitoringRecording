package cn.zhangheng.lmr.http_server.handler;

import cn.hutool.core.date.DateUtil;
import cn.hutool.core.util.StrUtil;
import cn.zhangheng.common.cache.CacheWithOnceLoadHelper;
import cn.zhangheng.common.setting.ConfigKit;
import cn.zhangheng.lmr.http_server.util.AuthResolvers;
import cn.zhangheng.lmr.http_server.util.CheckUtils;
import cn.zhangheng.record.bean.Setting;
import cn.zhangheng.record.http_server.router.AnnotationHandler;
import cn.zhangheng.record.http_server.router.AuthPolicy;
import cn.zhangheng.record.http_server.router.Endpoint;
import cn.zhangheng.record.http_server.router.RequestContext;
import cn.zhangheng.record.util.RoomUtils;
import com.zhangheng.bean.Message;

import java.io.File;
import java.lang.management.ClassLoadingMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.ThreadMXBean;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * 设备硬件监控：CPU、物理内存、磁盘、网络 + JVM 运行时 / 堆 / 内存池 / 线程 / 类加载 / GC。
 * <p>
 * 只读接口，普通令牌即可访问；但按「可选秘钥」处理：请求携带有效秘钥令牌才返回完整信息，
 * 否则主机名、账号、本地路径、网卡地址等敏感字段脱敏。页面每 3~10 秒轮询一次，因此不打 @OperationLog，
 * 避免审计日志被轮询刷屏。
 *
 * @author: ZhangHeng
 */
public class DeviceMonitorHandler extends AnnotationHandler {

    /** Windows 上枚举网卡（isUp/getMTU/getHardwareAddress）单次要 600ms 以上，网卡地址变化很慢，缓存 60 秒 */
    private static final long NETWORK_CACHE_MS = 60_000L;
    private static volatile List<Map<String, Object>> networkCache;
    private static volatile long networkCacheAt = 0L;

    /** 全量快照缓存 2 秒：页面每 3~10 秒轮询一次，多标签页刷新时共享同一份采集结果 */
    private static final long SNAPSHOT_CACHE_MS = 2_000L;
    /** 单次采集超时：磁盘枚举 + 目录统计偶发要 1 秒以上，留足余量 */
    private static final long SNAPSHOT_LOAD_TIMEOUT_MS = 5_000L;
    /** 接口侧等待上限，略大于采集超时 */
    private static final long SNAPSHOT_WAIT_TIMEOUT_MS = 6_000L;
    /** 采集失败后的冷却：别让异常采集把 CPU 打满 */
    private static final long SNAPSHOT_FAIL_COOL_DOWN_MS = 2_000L;
    private static final String SNAPSHOT_KEY = "status";

    /**
     * 全量快照缓存。缓存里存的是**未脱敏**的原始快照，
     * 脱敏视图在请求线程里对副本做，绝不动缓存对象。
     */
    private final CacheWithOnceLoadHelper<String, Map<String, Object>> snapshotHelper;

    public DeviceMonitorHandler(String prefix) {
        super(prefix, AuthResolvers.defaults());
        snapshotHelper = CacheWithOnceLoadHelper.<String, Map<String, Object>>builder(k -> snapshot())
                .cacheExpireMs(SNAPSHOT_CACHE_MS)
                .cacheMaxSize(1)
                .maxRetry(0)
                .loadTimeoutMs(SNAPSHOT_LOAD_TIMEOUT_MS)
                .pool(1, 1, 2)
                .holderMapMaxSize(4)
                .failCoolDownMs(SNAPSHOT_FAIL_COOL_DOWN_MS)
                .build();
        // 构造时预热：getSystemCpuLoad 首次调用要初始化 CPU 计数器（约 0.9 秒），网卡枚举也慢，
        // 放到服务器启动线程里做完，避免第一次打开页面卡一下
        try {
            cpuInfo();
            refreshNetworkCache();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 设备全量快照：一次请求把页面要的所有数据都带回去，避免前端轮询多个接口
     */
    @Endpoint(value = "/status", match = Endpoint.Match.EXACT, auth = AuthPolicy.NORMAL)
    public void status(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        // 可选秘钥：普通令牌可读，但只有本请求携带有效秘钥令牌才返回完整字段
        boolean desensitize = CheckUtils.needDesensitize(ctx);
        Map<String, Object> data = loadSnapshot();
        if (desensitize) {
            // 打码必须作用在副本上：缓存里是共享对象，就地改一次，之后所有请求（含带秘钥的）都成脱敏视图了
            data = copyMap(data);
            maskSensitive(data);
        }
        msg.setData(data);
        msg.setMessage(desensitize ? "设备状态获取成功（脱敏视图，验证操作秘钥可查看完整信息）" : "设备状态获取成功");
    }

    /**
     * 取全量快照：命中缓存直接返回；缓存过期时由 {@link CacheWithOnceLoadHelper} 合并并发请求，只采集一次。
     * <p>
     * 采集失败也返回空壳，让面板显示"暂无数据"，而不是把异常抛给接口变成 500。
     */
    private Map<String, Object> loadSnapshot() {
        try {
            return snapshotHelper.get(SNAPSHOT_KEY, SNAPSHOT_WAIT_TIMEOUT_MS);
        } catch (Exception e) {
            return Collections.emptyMap();
        }
    }

    /**
     * 递归复制 Map / List 结构；字符串、数字、布尔这些不可变值直接复用。
     * <p>
     * 只用于「脱敏前复制」—— {@link #maskSensitive(Map)} 是就地改字段，
     * 直接改缓存对象会把整份快照永久打成脱敏视图。
     */
    private static Object deepCopy(Object value) {
        if (value instanceof Map) {
            Map<Object, Object> copy = new LinkedHashMap<>();
            ((Map<?, ?>) value).forEach((k, v) -> copy.put(k, deepCopy(v)));
            return copy;
        }
        if (value instanceof List) {
            List<?> source = (List<?>) value;
            List<Object> copy = new ArrayList<>(source.size());
            for (Object item : source) {
                copy.add(deepCopy(item));
            }
            return copy;
        }
        return value;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> copyMap(Map<String, Object> source) {
        Object copy = deepCopy(source);
        return copy instanceof Map ? (Map<String, Object>) copy : new LinkedHashMap<>();
    }

    private Map<String, Object> snapshot() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("time", DateUtil.now());
        data.put("timestamp", System.currentTimeMillis());
        data.put("host", hostInfo());
        data.put("cpu", cpuInfo());
        data.put("memory", memoryInfo());
        data.put("jvm", jvmInfo());
        data.put("jvmMemory", jvmMemoryInfo());
        data.put("pools", memoryPools());
        data.put("gc", gcInfo());
        data.put("threads", threadInfo());
        data.put("classes", classInfo());
        data.put("disks", diskInfo());
        data.put("network", networkInfo());
        data.put("properties", systemProperties());
        return data;
    }

    /* ===================== 主机 / CPU / 内存 ===================== */

    private Map<String, Object> hostInfo() {
        Map<String, Object> host = new LinkedHashMap<>();
        host.put("name", safeHostName());
        host.put("os", System.getProperty("os.name"));
        host.put("osVersion", System.getProperty("os.version"));
        host.put("arch", System.getProperty("os.arch"));
        host.put("user", System.getProperty("user.name"));
        host.put("processors", Runtime.getRuntime().availableProcessors());
        host.put("cpuModel", StrUtil.blankToDefault(System.getenv("PROCESSOR_IDENTIFIER"),
                System.getProperty("os.arch")));
        host.put("jvmUptimeSec", ManagementFactory.getRuntimeMXBean().getUptime() / 1000);
        return host;
    }

    private Map<String, Object> cpuInfo() {
        Map<String, Object> cpu = new LinkedHashMap<>();
        double systemLoad = -1;
        double processLoad = -1;
        long processCpuTime = -1;
        java.lang.management.OperatingSystemMXBean base = ManagementFactory.getOperatingSystemMXBean();
        if (base instanceof com.sun.management.OperatingSystemMXBean) {
            com.sun.management.OperatingSystemMXBean sun = (com.sun.management.OperatingSystemMXBean) base;
            systemLoad = sun.getSystemCpuLoad();
            processLoad = sun.getProcessCpuLoad();
            processCpuTime = sun.getProcessCpuTime();
        }
        cpu.put("systemLoad", ratio(systemLoad));
        cpu.put("processLoad", ratio(processLoad));
        cpu.put("processCpuTimeMs", processCpuTime < 0 ? -1 : processCpuTime / 1_000_000L);
        cpu.put("loadAverage", base.getSystemLoadAverage());
        cpu.put("cores", Runtime.getRuntime().availableProcessors());
        return cpu;
    }

    private Map<String, Object> memoryInfo() {
        Map<String, Object> mem = new LinkedHashMap<>();
        long total = -1;
        long free = -1;
        long swapTotal = -1;
        long swapFree = -1;
        long committedVirtual = -1;
        java.lang.management.OperatingSystemMXBean base = ManagementFactory.getOperatingSystemMXBean();
        if (base instanceof com.sun.management.OperatingSystemMXBean) {
            com.sun.management.OperatingSystemMXBean sun = (com.sun.management.OperatingSystemMXBean) base;
            total = sun.getTotalPhysicalMemorySize();
            free = sun.getFreePhysicalMemorySize();
            swapTotal = sun.getTotalSwapSpaceSize();
            swapFree = sun.getFreeSwapSpaceSize();
            committedVirtual = sun.getCommittedVirtualMemorySize();
        }
        mem.put("physicalTotal", total);
        mem.put("physicalFree", free);
        mem.put("physicalUsed", total > 0 && free >= 0 ? total - free : -1);
        mem.put("physicalUsedRatio", total > 0 && free >= 0 ? round((double) (total - free) / total) : -1);
        mem.put("swapTotal", swapTotal);
        mem.put("swapFree", swapFree);
        mem.put("swapUsed", swapTotal > 0 && swapFree >= 0 ? swapTotal - swapFree : -1);
        mem.put("committedVirtual", committedVirtual);
        return mem;
    }

    /* ===================== JVM ===================== */

    private Map<String, Object> jvmInfo() {
        Map<String, Object> jvm = new LinkedHashMap<>();
        java.lang.management.RuntimeMXBean runtime = ManagementFactory.getRuntimeMXBean();
        String name = StrUtil.nullToEmpty(runtime.getName());
        String pid = name.contains("@") ? name.substring(0, name.indexOf('@')) : name;
        jvm.put("pid", pid);
        jvm.put("vmName", runtime.getVmName());
        jvm.put("vmVendor", runtime.getVmVendor());
        jvm.put("vmVersion", runtime.getVmVersion());
        jvm.put("specVersion", runtime.getSpecVersion());
        jvm.put("startTime", DateUtil.date(runtime.getStartTime()).toString());
        jvm.put("uptimeSec", runtime.getUptime() / 1000);
        jvm.put("args", runtime.getInputArguments());
        jvm.put("userDir", new File(System.getProperty("user.dir", ".")).getAbsolutePath());
        jvm.put("javaHome", System.getProperty("java.home"));
        return jvm;
    }

    private Map<String, Object> jvmMemoryInfo() {
        Map<String, Object> mem = new LinkedHashMap<>();
        mem.put("heap", usage(ManagementFactory.getMemoryMXBean().getHeapMemoryUsage()));
        mem.put("nonHeap", usage(ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage()));
        return mem;
    }

    private List<Map<String, Object>> memoryPools() {
        List<MemoryPoolMXBean> pools = new ArrayList<>(ManagementFactory.getMemoryPoolMXBeans());
        // 堆区在前，非堆在后；同类型按名称排序，展示更稳定
        pools.sort((a, b) -> {
            int byType = String.valueOf(a.getType()).compareTo(String.valueOf(b.getType()));
            return byType != 0 ? byType : a.getName().compareTo(b.getName());
        });
        List<Map<String, Object>> list = new ArrayList<>();
        for (MemoryPoolMXBean pool : pools) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", pool.getName());
            item.put("type", pool.getType() == java.lang.management.MemoryType.HEAP ? "HEAP" : "NON_HEAP");
            MemoryUsage usage = pool.getUsage();
            item.putAll(usage(usage));
            list.add(item);
        }
        return list;
    }

    private Map<String, Object> gcInfo() {
        Map<String, Object> gc = new LinkedHashMap<>();
        List<Map<String, Object>> collectors = new ArrayList<>();
        long count = 0;
        long time = 0;
        for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", bean.getName());
            item.put("count", bean.getCollectionCount());
            item.put("timeMs", bean.getCollectionTime());
            collectors.add(item);
            if (bean.getCollectionCount() > 0) count += bean.getCollectionCount();
            if (bean.getCollectionTime() > 0) time += bean.getCollectionTime();
        }
        gc.put("collectors", collectors);
        gc.put("totalCount", count);
        gc.put("totalTimeMs", time);
        return gc;
    }

    private Map<String, Object> threadInfo() {
        ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        Map<String, Object> threads = new LinkedHashMap<>();
        threads.put("count", bean.getThreadCount());
        threads.put("peak", bean.getPeakThreadCount());
        threads.put("daemon", bean.getDaemonThreadCount());
        threads.put("totalStarted", bean.getTotalStartedThreadCount());
        long[] deadlocked = null;
        try {
            deadlocked = bean.findDeadlockedThreads();
        } catch (Throwable ignored) {
            // 部分 JVM 未开启 synchronizer 监控，取不到就当没有
        }
        threads.put("deadlocked", deadlocked == null ? 0 : deadlocked.length);
        return threads;
    }

    private Map<String, Object> classInfo() {
        ClassLoadingMXBean bean = ManagementFactory.getClassLoadingMXBean();
        Map<String, Object> classes = new LinkedHashMap<>();
        classes.put("loaded", bean.getLoadedClassCount());
        classes.put("totalLoaded", bean.getTotalLoadedClassCount());
        classes.put("unloaded", bean.getUnloadedClassCount());
        return classes;
    }

    /* ===================== 磁盘 ===================== */

    private static final long GB = 1024L * 1024L * 1024L;

    /**
     * 项目涉及的目录按所在磁盘分组：同一块盘上的目录合并成一张卡，
     * 这样「程序目录 + 录制目录 + 历史库」都在 D 盘时只显示一个 D 盘。
     */
    private Map<String, Object> diskInfo() {
        Map<String, Object> disks = new LinkedHashMap<>();
        Path userDir = new File(System.getProperty("user.dir", ".")).getAbsoluteFile().toPath();
        Path recordRoot = RoomUtils.getRecordRoot();
        Path database = storageDatabasePath(userDir);
        Path logDir = userDir.resolve("logs");
        Path roomDir = userDir.resolve("room");

        Setting setting = ConfigKit.get(Setting.class);
        int warnFreeGb = setting == null ? -1 : setting.getRecordHealthDiskFreeGb();

        List<Map<String, Object>> refs = new ArrayList<>();
        addDirRef(refs, "program", "程序目录", userDir, "程序与配置");
        addDirRef(refs, "record", "录制目录", recordRoot, "录制视频、监听日志");
        addDirRef(refs, "database", "历史数据库", database, "直播历史 SQLite");
        addDirRef(refs, "log", "程序日志", logDir, "运行日志");
        addDirRef(refs, "room", "房间配置", roomDir, "房间配置");

        Map<String, Map<String, Object>> byRoot = new LinkedHashMap<>();
        for (Map<String, Object> ref : refs) {
            Path path = (Path) ref.get("_path");
            Map<String, Object> dir = new LinkedHashMap<>();
            dir.put("key", ref.get("key"));
            dir.put("label", ref.get("label"));
            dir.put("path", path.toString());
            dir.put("exists", Files.exists(path));
            dir.put("note", ref.get("note"));
            addGroupDir(byRoot, path, dir);
            Map<String, Object> group = byRoot.get(rootOf(path).toString());
            if ("record".equals(ref.get("key"))) group.put("recordDisk", true);
            if ("program".equals(ref.get("key"))) group.put("programDisk", true);
        }

        List<Map<String, Object>> groups = new ArrayList<>(byRoot.values());
        // 录制盘最先，其次程序盘，其余按盘符排序
        groups.sort((a, b) -> {
            boolean ra = Boolean.TRUE.equals(a.get("recordDisk"));
            boolean rb = Boolean.TRUE.equals(b.get("recordDisk"));
            if (ra != rb) return ra ? -1 : 1;
            boolean pa = Boolean.TRUE.equals(a.get("programDisk"));
            boolean pb = Boolean.TRUE.equals(b.get("programDisk"));
            if (pa != pb) return pa ? -1 : 1;
            return String.valueOf(a.get("root")).compareTo(String.valueOf(b.get("root")));
        });
        disks.put("groups", groups);
        disks.put("recordRoot", recordRoot.toString());
        disks.put("databasePath", database.toString());
        disks.put("warnFreeGb", warnFreeGb);

        // 全部磁盘卷，前端做补充列表
        List<Map<String, Object>> roots = new ArrayList<>();
        File[] files = File.listRoots();
        if (files != null) {
            for (File root : files) {
                try {
                    long total = root.getTotalSpace();
                    if (total <= 0) continue;
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("root", root.getAbsolutePath());
                    item.put("total", total);
                    item.put("free", root.getFreeSpace());
                    item.put("usable", root.getUsableSpace());
                    item.put("used", Math.max(0, total - root.getUsableSpace()));
                    item.put("usedRatio", round((double) (total - root.getUsableSpace()) / total));
                    item.put("type", fileStoreType(root.toPath()));
                    roots.add(item);
                } catch (Throwable ignored) {
                    // 个别卷（光驱/网络盘）取不到容量就跳过
                }
            }
        }
        disks.put("roots", roots);
        return disks;
    }

    private void addDirRef(List<Map<String, Object>> refs, String key, String label, Path path, String note) {
        Map<String, Object> ref = new LinkedHashMap<>();
        ref.put("key", key);
        ref.put("label", label);
        ref.put("_path", path);
        ref.put("note", note);
        refs.add(ref);
    }

    /** 目录所在磁盘容量；同一块盘只建一次分组 */
    private void addGroupDir(Map<String, Map<String, Object>> byRoot, Path path, Map<String, Object> dir) {
        Path root = rootOf(path);
        String key = root.toString();
        Map<String, Object> group = byRoot.get(key);
        if (group == null) {
            group = new LinkedHashMap<>();
            group.put("root", key);
            group.put("type", fileStoreType(root));
            long total = -1;
            long usable = -1;
            try {
                File rootFile = root.toFile();
                total = rootFile.getTotalSpace();
                usable = rootFile.getUsableSpace();
                group.put("free", rootFile.getFreeSpace());
            } catch (Throwable ignored) {
                // 个别卷取不到容量时仍展示目录，容量显示 -
            }
            group.put("total", total);
            group.put("usable", usable);
            group.put("used", total > 0 && usable >= 0 ? total - usable : -1);
            group.put("usedRatio", total > 0 && usable >= 0 ? round((double) (total - usable) / total) : -1);
            group.put("recordDisk", false);
            group.put("programDisk", false);
            group.put("dirs", new ArrayList<Map<String, Object>>());
            byRoot.put(key, group);
        }
        int warnGb = 0;
        try {
            Setting setting = ConfigKit.get(Setting.class);
            warnGb = setting == null ? 0 : setting.getRecordHealthDiskFreeGb();
        } catch (Throwable ignored) {
        }
        Object usable = group.get("usable");
        group.put("low", warnGb > 0 && usable instanceof Long && (Long) usable >= 0 && (Long) usable < warnGb * GB);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> dirs = (List<Map<String, Object>>) group.get("dirs");
        dirs.add(dir);
    }

    private Path storageDatabasePath(Path userDir) {
        try {
            Setting setting = ConfigKit.get(Setting.class);
            String path = setting == null ? null : setting.getStoragePath();
            if (StrUtil.isBlank(path)) path = "data/live-storage.db";
            Path p = Paths.get(path);
            return p.isAbsolute() ? p : userDir.resolve(p).normalize();
        } catch (Throwable e) {
            return userDir.resolve("data/live-storage.db");
        }
    }

    private Path rootOf(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        Path parent = absolute.getParent();
        while (parent != null) {
            absolute = parent;
            parent = parent.getParent();
        }
        return absolute;
    }

    private String fileStoreType(Path path) {
        try {
            FileStore store = Files.getFileStore(path);
            String name = StrUtil.nullToEmpty(store.name());
            String type = StrUtil.nullToEmpty(store.type());
            if (StrUtil.isBlank(type) || type.equals(name)) return name;
            return StrUtil.isBlank(name) ? type : type + " / " + name;
        } catch (Throwable e) {
            return "";
        }
    }

    /* ===================== 网络 ===================== */

    private List<Map<String, Object>> networkInfo() {
        List<Map<String, Object>> cache = networkCache;
        if (cache != null && System.currentTimeMillis() - networkCacheAt < NETWORK_CACHE_MS) {
            return cache;
        }
        return refreshNetworkCache();
    }

    private synchronized List<Map<String, Object>> refreshNetworkCache() {
        long now = System.currentTimeMillis();
        if (networkCache != null && now - networkCacheAt < NETWORK_CACHE_MS) {
            return networkCache;
        }
        List<Map<String, Object>> list = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface nic = interfaces.nextElement();
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", nic.getName());
                item.put("displayName", StrUtil.nullToEmpty(nic.getDisplayName()));
                item.put("up", nic.isUp());
                item.put("virtual", nic.isVirtual());
                item.put("loopback", nic.isLoopback());
                item.put("mtu", nic.getMTU());
                item.put("mac", mac(nic));
                List<String> ips = new ArrayList<>();
                Enumeration<InetAddress> addresses = nic.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress address = addresses.nextElement();
                    ips.add(address.getHostAddress());
                }
                item.put("addresses", ips);
                list.add(item);
            }
        } catch (Throwable ignored) {
        }
        // 已启用的网卡排前面，其次优先有真实地址的物理网卡；未启用 / 回环 / 虚拟网卡靠后
        list.sort((a, b) -> {
            int cmp = Boolean.compare(boolValue(b.get("up")), boolValue(a.get("up")));
            if (cmp != 0) return cmp;
            cmp = Boolean.compare(boolValue(a.get("loopback")), boolValue(b.get("loopback")));
            if (cmp != 0) return cmp;
            cmp = Boolean.compare(boolValue(hasRealAddress(b)), boolValue(hasRealAddress(a)));
            if (cmp != 0) return cmp;
            cmp = Boolean.compare(boolValue(a.get("virtual")), boolValue(b.get("virtual")));
            if (cmp != 0) return cmp;
            return String.valueOf(a.get("name")).compareTo(String.valueOf(b.get("name")));
        });
        networkCache = list;
        networkCacheAt = now;
        return list;
    }

    /** 网卡是否拥有除 127.* / ::1 之外的地址，用于把真正联机的网卡排在前面 */
    private boolean hasRealAddress(Map<String, Object> item) {
        Object addresses = item.get("addresses");
        if (addresses instanceof List) {
            for (Object address : (List<?>) addresses) {
                String ip = String.valueOf(address);
                if (!ip.startsWith("127.") && !"0:0:0:0:0:0:0:1".equals(ip) && !"::1".equals(ip)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean boolValue(Object value) {
        return value instanceof Boolean && (Boolean) value;
    }

    private String mac(NetworkInterface nic) {
        try {
            byte[] bytes = nic.getHardwareAddress();
            if (bytes == null || bytes.length == 0) return "";
            StringBuilder sb = new StringBuilder();
            for (byte b : bytes) {
                if (sb.length() > 0) sb.append(':');
                sb.append(String.format("%02X", b));
            }
            return sb.toString();
        } catch (Throwable e) {
            return "";
        }
    }

    /* ===================== 系统属性 ===================== */

    private Map<String, String> systemProperties() {
        Map<String, String> out = new LinkedHashMap<>();
        Properties props = System.getProperties();
        String[] keys = {"os.name", "os.version", "os.arch", "file.encoding", "sun.jnu.encoding",
                "user.timezone", "user.language", "java.version", "java.vendor", "java.vm.name",
                "java.vm.info", "java.home", "user.dir", "java.io.tmpdir", "sun.arch.data.model"};
        for (String key : keys) {
            String value = props.getProperty(key);
            if (value == null) continue;
            out.put(key, value);
        }
        return out;
    }

    /* ===================== 脱敏（可选秘钥） ===================== */

    /**
     * 未携带秘钥令牌时的脱敏：主机名、账号、本地路径、启动参数里的路径、网卡 MAC/IP 打码，
     * 容量、占用率、JVM 指标等监控数字全部保留。
     */
    private void maskSensitive(Map<String, Object> data) {
        Map<String, Object> host = asMap(data.get("host"));
        if (host != null) {
            host.put("name", maskName(asStr(host.get("name"))));
            host.put("user", "***");
        }

        Map<String, Object> jvm = asMap(data.get("jvm"));
        if (jvm != null) {
            jvm.put("userDir", maskPath(asStr(jvm.get("userDir"))));
            jvm.put("javaHome", maskPath(asStr(jvm.get("javaHome"))));
            Object args = jvm.get("args");
            if (args instanceof List) {
                jvm.put("args", maskArgs((List<?>) args));
            }
        }

        Map<String, Object> disks = asMap(data.get("disks"));
        if (disks != null) {
            Object groups = disks.get("groups");
            if (groups instanceof List) {
                for (Object item : (List<?>) groups) {
                    Map<String, Object> group = asMap(item);
                    if (group == null) continue;
                    Object dirs = group.get("dirs");
                    if (dirs instanceof List) {
                        for (Object dirItem : (List<?>) dirs) {
                            Map<String, Object> dir = asMap(dirItem);
                            if (dir != null) dir.put("path", maskPath(asStr(dir.get("path"))));
                        }
                    }
                }
            }
            disks.put("recordRoot", maskPath(asStr(disks.get("recordRoot"))));
            disks.put("databasePath", maskPath(asStr(disks.get("databasePath"))));
            // roots 只含盘符（C:\ 之类），不涉及目录，保留原值
        }

        Object network = data.get("network");
        if (network instanceof List) {
            // 网卡列表是 60 秒缓存对象，脱敏必须复制一份，不能就地改缓存
            List<Map<String, Object>> masked = new ArrayList<>();
            for (Object item : (List<?>) network) {
                Map<String, Object> src = asMap(item);
                if (src == null) continue;
                Map<String, Object> copy = new LinkedHashMap<>(src);
                copy.put("mac", maskMac(asStr(src.get("mac"))));
                Object addresses = src.get("addresses");
                if (addresses instanceof List) {
                    List<String> ips = new ArrayList<>();
                    for (Object ip : (List<?>) addresses) {
                        ips.add(maskIp(asStr(ip)));
                    }
                    copy.put("addresses", ips);
                }
                masked.add(copy);
            }
            data.put("network", masked);
        }

        Object properties = data.get("properties");
        if (properties instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> props = (Map<String, Object>) properties;
            for (String key : new String[]{"java.home", "user.dir", "java.io.tmpdir"}) {
                Object value = props.get(key);
                if (value != null) props.put(key, maskPath(String.valueOf(value)));
            }
        }
    }

    /** 主机名只留首字：张*** */
    private String maskName(String name) {
        if (StrUtil.isBlank(name)) return name;
        return name.length() <= 2 ? "***" : name.substring(0, 1) + "***";
    }

    /**
     * 路径脱敏：保留卷根（D:\）和文件名，中间目录一律 ***。
     * 目录 → D:\***；文件 → D:\***\live-storage.db
     */
    private String maskPath(String path) {
        if (StrUtil.isBlank(path)) return path;
        try {
            Path p = Paths.get(path);
            Path fileNamePath = p.getFileName();
            String fileName = fileNamePath == null ? "" : fileNamePath.toString();
            String root = p.getRoot() == null ? "" : p.getRoot().toString();
            boolean isFile = fileName.length() > 0
                    && (Files.isRegularFile(p) || fileName.matches("(?i).+\\.(db|log|json|jar|properties|txt|bat|cmd|exe|yaml|yml|ini)"));
            return isFile ? root + "***" + File.separator + fileName : root + "***";
        } catch (Throwable e) {
            return "***";
        }
    }

    /** 启动参数：-cp 的值整体打码，-Dxxx=路径 只打码值，单独的路径参数按路径脱敏 */
    private List<String> maskArgs(List<?> args) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            String raw = asStr(args.get(i));
            if (raw == null) continue;
            if ("-cp".equals(raw) || "-classpath".equals(raw)) {
                out.add(raw);
                if (i + 1 < args.size()) {
                    out.add("***");
                    i++;
                }
                continue;
            }
            int eq = raw.indexOf('=');
            if (raw.startsWith("-D") && eq > 1) {
                String value = raw.substring(eq + 1);
                out.add(raw.substring(0, eq + 1) + (looksLikePath(value) ? "***" : value));
                continue;
            }
            int colon = raw.indexOf(':');
            if (colon > 1 && (raw.startsWith("-javaagent:") || raw.startsWith("-Xbootclasspath"))) {
                out.add(raw.substring(0, colon + 1) + "***");
                continue;
            }
            out.add(looksLikePath(raw) ? maskPath(raw) : raw);
        }
        return out;
    }

    private boolean looksLikePath(String value) {
        return StrUtil.isNotBlank(value) && (value.contains(":\\") || value.startsWith("/") || value.contains("\\\\"));
    }

    /** MAC 只留最后两段：**:**:**:**:**:AA:BB */
    private String maskMac(String mac) {
        if (StrUtil.isBlank(mac)) return mac;
        String[] parts = mac.split(":");
        if (parts.length < 3) return "***";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length - 2; i++) {
            if (sb.length() > 0) sb.append(':');
            sb.append("**");
        }
        sb.append(':').append(parts[parts.length - 2]).append(':').append(parts[parts.length - 1]);
        return sb.toString();
    }

    /** IPv4 只保留前两段：192.168.*.*；回环地址原样保留，IPv6 整体打码 */
    private String maskIp(String ip) {
        if (StrUtil.isBlank(ip)) return ip;
        if (ip.startsWith("127.")) return ip;
        String[] parts = ip.split("\\.");
        if (parts.length == 4) return parts[0] + "." + parts[1] + ".*.*";
        return "***";
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : null;
    }

    private String asStr(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /* ===================== 工具 ===================== */

    private Map<String, Object> usage(MemoryUsage usage) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("used", usage.getUsed());
        item.put("committed", usage.getCommitted());
        item.put("max", usage.getMax());
        item.put("usedRatio", usage.getMax() > 0 ? round((double) usage.getUsed() / usage.getMax()) : -1);
        return item;
    }

    private String safeHostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Throwable e) {
            return StrUtil.nullToEmpty(System.getProperty("user.name"));
        }
    }

    /** 统一保留 4 位小数，取不到统一返回 -1，避免前端出现 NaN / Infinity */
    private double ratio(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value) || value < 0) return -1;
        return round(value);
    }

    private double round(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) return -1;
        return Math.round(value * 10000d) / 10000d;
    }
}
