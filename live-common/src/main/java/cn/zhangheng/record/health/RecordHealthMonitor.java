package cn.zhangheng.record.health;

import cn.zhangheng.record.alert.AlertLevel;
import cn.zhangheng.record.alert.AlertService;
import cn.zhangheng.record.bean.Setting;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: 录制健康检查器：一个守护线程，按 record.health.intervalSec 轮询所有在监听的房间，
 * 命中以下情况就通过 {@link AlertService} 推送告警：
 * <ul>
 *     <li>启动超时：开了录制、开播了，但录制器迟迟没建起来；</li>
 *     <li>录制停滞：录制文件体积在窗口期内几乎不增长（推流断了、ffmpeg 卡死、磁盘写不进去）；</li>
 *     <li>录制反复异常：窗口期内异常次数达到阈值；</li>
 *     <li>磁盘不足：录制盘剩余空间低于阈值，严重不足升级为 ERROR。</li>
 * </ul>
 * 停滞且开启 record.health.autoRestart 时会自动重启录制，每个场次最多重试 3 次、间隔 5 分钟，
 * 避免「重启 → 仍失败 → 再重启」死循环。
 */
public final class RecordHealthMonitor {

    private static final Logger log = LoggerFactory.getLogger(RecordHealthMonitor.class);

    private static final RecordHealthMonitor INSTANCE = new RecordHealthMonitor();

    /** 调度粒度：比最小检查周期还小，各房间按自己的 intervalSec 决定这一轮是否检查 */
    private static final long TICK_SECONDS = 15L;
    private static final int MAX_RESTART_PER_SESSION = 3;
    private static final long RESTART_GAP_MS = TimeUnit.MINUTES.toMillis(5);
    private static final long GB = 1024L * 1024 * 1024;

    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private volatile ScheduledExecutorService scheduler;

    private RecordHealthMonitor() {
    }

    public static RecordHealthMonitor get() {
        return INSTANCE;
    }

    /**
     * 注册（或替换）一个房间的探针
     */
    public void register(RecordHealthProbe probe, Setting setting) {
        if (probe == null || setting == null) {
            return;
        }
        Entry entry = new Entry(probe, setting);
        entries.put(probe.key(), entry);
        ensureScheduler();
        log.debug("录制健康检查已注册：{}", probe.key());
    }

    public void unregister(String key) {
        if (key == null) {
            return;
        }
        if (entries.remove(key) != null) {
            log.debug("录制健康检查已注销：{}", key);
        }
    }

    public void unregister(RecordHealthProbe probe) {
        if (probe != null) {
            unregister(probe.key());
        }
    }

    /**
     * 当前纳入检查的房间（供 /alert/status 展示）
     */
    public List<Map<String, Object>> describe() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Entry entry : entries.values()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", entry.probe.key());
            try {
                HealthSnapshot snap = entry.probe.snapshot();
                if (snap != null) {
                    item.put("room", snap.displayName());
                    item.put("living", snap.isLiving());
                    item.put("recording", snap.isRecorderRunning());
                    item.put("sizeBytes", snap.getSizeBytes());
                    item.put("stallCount", entry.stallCount);
                    item.put("restartCount", entry.restartCount);
                }
            } catch (Exception e) {
                item.put("error", e.getMessage());
            }
            list.add(item);
        }
        return list;
    }

    private void ensureScheduler() {
        if (scheduler != null && !scheduler.isShutdown()) {
            return;
        }
        synchronized (this) {
            if (scheduler != null && !scheduler.isShutdown()) {
                return;
            }
            scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "record-health");
                t.setDaemon(true);
                return t;
            });
            scheduler.scheduleWithFixedDelay(this::tickSafely, TICK_SECONDS, TICK_SECONDS, TimeUnit.SECONDS);
        }
    }

    private void tickSafely() {
        try {
            tick();
        } catch (Throwable e) {
            // 健康检查自身出错不能把守护线程搞死
            log.warn("录制健康检查执行异常：{}", e.getMessage());
        }
    }

    /**
     * 立即按指定时刻检查一轮（忽略周期节流）。用于测试与「手动体检」，
     * 正常运行时由守护线程调用 {@link #tick()}。
     */
    public void checkOnce(long now) {
        for (Entry entry : entries.values()) {
            if (!entry.setting.isRecordHealthEnabled()) {
                continue;
            }
            try {
                check(entry, now);
            } catch (Exception e) {
                log.debug("录制健康检查跳过 {}：{}", entry.probe.key(), e.getMessage());
            }
            entry.lastCheckMs = now;
        }
    }

    public void checkOnce() {
        checkOnce(System.currentTimeMillis());
    }

    private void tick() {
        long now = System.currentTimeMillis();
        for (Entry entry : entries.values()) {
            Setting setting = entry.setting;
            if (!setting.isRecordHealthEnabled()) {
                continue;
            }
            long intervalMs = Math.max(15, setting.getRecordHealthIntervalSec()) * 1000L;
            if (now - entry.lastCheckMs < intervalMs) {
                continue;
            }
            entry.lastCheckMs = now;
            try {
                check(entry, now);
            } catch (Exception e) {
                log.debug("录制健康检查跳过 {}：{}", entry.probe.key(), e.getMessage());
            }
        }
    }

    private void check(Entry entry, long now) {
        Setting setting = entry.setting;
        HealthSnapshot snap = entry.probe.snapshot();
        if (snap == null) {
            return;
        }
        if (!snap.isLiving()) {
            // 下播后状态清零，下一场重新开始计数（重启次数也重新给 3 次）
            entry.resetSession();
            return;
        }
        String room = snap.displayName();

        // 1. 启动超时：开了录制但录制器一直没建起来
        if (snap.isRecordEnabled() && snap.isStartPending() && !snap.isRecorderRunning()) {
            if (entry.pendingSinceMs <= 0) {
                entry.pendingSinceMs = now;
            }
            long timeout = Math.max(30, setting.getRecordHealthStartupTimeoutSec()) * 1000L;
            if (now - entry.pendingSinceMs > timeout) {
                entry.alert.send(AlertLevel.WARN, AlertService.MONITOR_CATEGORY, "start-timeout",
                        "录制启动超时 · " + room,
                        "已开播且录制已开启，但录制器超过 " + (timeout / 1000) + " 秒仍未就绪。\n"
                                + "常见原因：取不到直播流、ffmpeg 启动失败、录制目录不可写。\n"
                                + "本场次会继续按监听周期重试。",
                        snap.getRoomKey());
            }
        } else {
            entry.pendingSinceMs = 0;
        }

        // 2. 直播中、录制开关打开，却长时间没有录制器
        if (snap.isRecordEnabled() && !snap.isRecorderPresent() && !snap.isStartPending()) {
            if (entry.noRecorderSinceMs <= 0) {
                entry.noRecorderSinceMs = now;
            }
            long timeout = Math.max(30, setting.getRecordHealthStartupTimeoutSec()) * 1000L;
            if (now - entry.noRecorderSinceMs > timeout) {
                entry.alert.send(AlertLevel.WARN, AlertService.MONITOR_CATEGORY, "no-recorder",
                        "直播中但未在录制 · " + room,
                        "录制开关是打开的，但已经 " + (timeout / 1000) + " 秒没有可用的录制器。\n"
                                + "请检查面板里的录制状态，或确认直播流是否可用。",
                        snap.getRoomKey());
            }
        } else {
            entry.noRecorderSinceMs = 0;
        }

        // 3. 录制停滞：体积长时间不增长
        if (snap.isRecorderRunning()) {
            long minBytes = Math.max(1024L, setting.getRecordHealthStallMinBytes());
            if (entry.lastSize < 0 || entry.lastRecorderStartMs != snap.getRecorderStartMs()) {
                // 新的一路录制：重新建立基线
                entry.lastRecorderStartMs = snap.getRecorderStartMs();
                entry.lastSize = snap.getSizeBytes();
                entry.lastGrowMs = now;
                entry.stallCount = 0;
            } else if (snap.getSizeBytes() > entry.lastSize + minBytes) {
                entry.lastSize = snap.getSizeBytes();
                entry.lastGrowMs = now;
                entry.stallCount = 0;
            } else {
                long window = Math.max(60, setting.getRecordHealthStallWindowSec()) * 1000L;
                if (now - entry.lastGrowMs > window) {
                    entry.stallCount++;
                    entry.lastGrowMs = now;
                    AlertLevel level = entry.stallCount >= 3 ? AlertLevel.ERROR : AlertLevel.WARN;
                    String restartNote;
                    boolean willRestart = false;
                    if (!setting.isRecordHealthAutoRestart()) {
                        restartNote = "未开启自动重启，请手动检查。";
                    } else if (entry.restartCount >= MAX_RESTART_PER_SESSION) {
                        restartNote = "本场次已自动重启 " + entry.restartCount + " 次，已达上限，等待人工处理。";
                    } else if (now - entry.lastRestartMs < RESTART_GAP_MS) {
                        restartNote = "距上次自动重启不足 " + (RESTART_GAP_MS / 60000) + " 分钟，暂不重复重启。";
                    } else {
                        willRestart = true;
                        restartNote = "已触发自动重启录制（本场次第 " + (entry.restartCount + 1) + " 次尝试）。";
                    }
                    entry.alert.send(level, AlertService.MONITOR_CATEGORY, "record-stall",
                            "录制疑似停滞 · " + room,
                            "录制文件在 " + (window / 1000) + " 秒内几乎没有增长（当前 "
                                    + com.zhangheng.file.FileUtil.fileSizeStr(snap.getSizeBytes()) + "）。\n"
                                    + "文件：" + (snap.getSaveFilePath() == null ? "-" : snap.getSaveFilePath()) + "\n"
                                    + restartNote,
                            snap.getRoomKey());
                    if (willRestart) {
                        maybeRestart(entry, snap, now);
                    }
                }
            }
        } else {
            entry.lastSize = -1;
            entry.stallCount = 0;
        }

        // 4. 录制异常次数达到阈值
        int errorLimit = Math.max(1, setting.getRecordHealthErrorLimit());
        if (snap.getRecentErrorCount() >= errorLimit) {
            entry.alert.send(AlertLevel.ERROR, AlertService.MONITOR_CATEGORY, "error-loop",
                    "录制反复异常 · " + room,
                    "最近 " + setting.getRecordHealthErrorWindowSec() + " 秒内录制异常 "
                            + snap.getRecentErrorCount() + " 次（阈值 " + errorLimit + "）。\n"
                            + "请检查 ffmpeg/网络/磁盘，必要时停止本房间监听后重启。",
                    snap.getRoomKey());
        }

        // 5. 磁盘空间
        long free = snap.getDiskFreeBytes();
        long threshold = Math.max(0, setting.getRecordHealthDiskFreeGb()) * GB;
        if (free >= 0 && threshold > 0 && free < threshold) {
            boolean critical = free < GB;
            entry.alert.send(critical ? AlertLevel.ERROR : AlertLevel.WARN, AlertService.SYSTEM_CATEGORY,
                    critical ? "disk-critical" : "disk-low",
                    (critical ? "录制盘空间严重不足 · " : "录制盘空间不足 · ") + room,
                    "录制目录剩余空间：" + com.zhangheng.file.FileUtil.fileSizeStr(free) + "\n"
                            + "目录：" + (snap.getSaveFilePath() == null ? "-" : snap.getSaveFilePath()) + "\n"
                            + (critical ? "已不足 1GB，录制很可能随时中断，请立即清理。" : "低于阈值 "
                            + setting.getRecordHealthDiskFreeGb() + "GB，建议尽快清理。"),
                    snap.getRoomKey());
        }
    }

    private void maybeRestart(Entry entry, HealthSnapshot snap, long now) {
        if (entry.restartCount >= MAX_RESTART_PER_SESSION) {
            log.warn("{} 本场次已自动重启 {} 次，停止继续重启，等待人工处理", snap.getRoomKey(), entry.restartCount);
            return;
        }
        if (now - entry.lastRestartMs < RESTART_GAP_MS) {
            return;
        }
        entry.restartCount++;
        entry.lastRestartMs = now;
        log.warn("{} 录制停滞，执行第 {} 次自动重启", snap.getRoomKey(), entry.restartCount);
        entry.probe.restartRecording();
    }

    /**
     * 单个房间的检查上下文
     */
    private static final class Entry {
        final RecordHealthProbe probe;
        final Setting setting;
        final AlertService alert;

        long lastCheckMs;
        long pendingSinceMs;
        long noRecorderSinceMs;
        long lastSize = -1;
        long lastGrowMs;
        long lastRecorderStartMs;
        long lastRestartMs;
        int stallCount;
        int restartCount;

        Entry(RecordHealthProbe probe, Setting setting) {
            this.probe = probe;
            this.setting = setting;
            this.alert = new AlertService(setting);
        }

        void resetSession() {
            pendingSinceMs = 0;
            noRecorderSinceMs = 0;
            lastSize = -1;
            lastGrowMs = 0;
            lastRecorderStartMs = 0;
            stallCount = 0;
            restartCount = 0;
        }
    }
}

