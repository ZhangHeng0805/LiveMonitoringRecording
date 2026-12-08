package cn.zhangheng.record.health;

import cn.zhangheng.record.alert.AlertService;
import cn.zhangheng.record.bean.Setting;
import cn.zhangheng.record.health.check.DanmakuConnectionCheck;
import cn.zhangheng.record.health.check.DiskSpaceCheck;
import cn.zhangheng.record.health.check.ListenRefreshCheck;
import cn.zhangheng.record.health.check.RecordingHealthCheck;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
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
 * @description: 房间健康检查调度器。只做三件事：
 * <ol>
 *     <li>维护「房间 → 探针 + 一组检查规则」的注册表；</li>
 *     <li>一条守护线程按 TICK_SECONDS 驱动，按每条规则自己的周期节流；</li>
 *     <li>每轮只取一次房间快照，包成 {@link RoomHealthContext} 交给规则。</li>
 * </ol>
 * 具体判定分别落在 health.check 下：录制（启动/停滞/异常次数）、磁盘空间、弹幕连接、监听刷新。
 * 新增规则实现 {@link RoomHealthCheck} 后在这里挂上即可，不用再改调度逻辑。
 */
public final class RoomHealthMonitor {

    private static final Logger log = LoggerFactory.getLogger(RoomHealthMonitor.class);

    private static final RoomHealthMonitor INSTANCE = new RoomHealthMonitor();

    /** 调度粒度：比最小检查周期还小，各规则按自己的 intervalSeconds 决定这一轮是否检查 */
    private static final long TICK_SECONDS = 15L;
    private static final long MIN_INTERVAL_SECONDS = 15L;

    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private volatile ScheduledExecutorService scheduler;

    private RoomHealthMonitor() {
    }

    public static RoomHealthMonitor get() {
        return INSTANCE;
    }

    /**
     * 注册（或替换）一个房间的探针
     */
    public void register(RoomHealthProbe probe, Setting setting) {
        if (probe == null || setting == null) {
            return;
        }
        if (!setting.isRecordHealthEnabled() && !setting.isDanmakuHealthEnabled()
                && !setting.isRefreshHealthEnabled()) {
            return;
        }
        entries.put(probe.key(), new Entry(probe, setting));
        ensureScheduler();
        log.debug("房间健康检查已注册：{}", probe.key());
    }

    public void unregister(String key) {
        if (key == null) {
            return;
        }
        if (entries.remove(key) != null) {
            log.debug("房间健康检查已注销：{}", key);
        }
    }

    public void unregister(RoomHealthProbe probe) {
        if (probe != null) {
            unregister(probe.key());
        }
    }

    /**
     * 已注册房间的当前状态（给 /alert/status 面板用），只读内存快照
     */
    public List<Map<String, Object>> describe() {
        List<Map<String, Object>> list = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (Entry entry : entries.values()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", entry.probe.key());
            item.put("checks", entry.checkCodes());
            entry.invalidate();
            HealthSnapshot snapshot = entry.snapshot(now);
            if (snapshot != null) {
                item.put("room", snapshot.displayName());
                item.put("living", snapshot.isLiving());
                item.put("recording", snapshot.isRecorderRunning());
                item.put("sizeBytes", snapshot.getSizeBytes());
                item.put("danmakuEnabled", snapshot.isDanmakuEnabled());
                item.put("danmakuConnected", snapshot.isDanmakuConnected());
                item.put("danmakuState", snapshot.getDanmakuState());
                item.put("danmakuConnectedSinceMs", snapshot.getDanmakuConnectedSinceMs());
                item.put("danmakuLastActiveMs", snapshot.getDanmakuLastActiveMs());
                RefreshHealthSnapshot refresh = snapshot.getRefreshHealth();
                if (refresh != null) {
                    item.put("refreshAttempts", refresh.getAttempts());
                    item.put("refreshFailures", refresh.getFailures());
                    item.put("refreshConsecutiveFailures", refresh.getConsecutiveFailures());
                    item.put("refreshLastAttemptMs", refresh.getLastAttemptMs());
                    item.put("refreshLastSuccessMs", refresh.getLastSuccessMs());
                    item.put("refreshLastFailureMs", refresh.getLastFailureMs());
                    item.put("refreshLastCostMs", refresh.getLastCostMs());
                    item.put("refreshRunning", refresh.isRunning());
                    item.put("refreshLastError", refresh.getLastError());
                }
            }
            for (Slot slot : entry.slots) {
                // 保留原先面板用到的计数器字段
                if (slot.check instanceof RecordingHealthCheck) {
                    RecordingHealthCheck check = (RecordingHealthCheck) slot.check;
                    item.put("stallCount", check.getStallCount());
                    item.put("restartCount", check.getRestartCount());
                } else if (slot.check instanceof DanmakuConnectionCheck) {
                    DanmakuConnectionCheck check = (DanmakuConnectionCheck) slot.check;
                    item.put("danmakuStallCount", check.getStallCount());
                    item.put("danmakuReconnectCount", check.getReconnectAttempt());
                }
            }
            list.add(item);
        }
        return list;
    }

    /**
     * 立即按指定时刻检查一轮（忽略周期节流）。用于测试与「手动体检」。
     */
    public synchronized void checkOnce(long now) {
        for (Entry entry : entries.values()) {
            entry.invalidate();
            for (Slot slot : entry.slots) {
                if (!isEnabled(entry, slot)) {
                    continue;
                }
                slot.lastRunMs = now;
                runCheck(entry, slot, now);
            }
        }
    }

    public void checkOnce() {
        checkOnce(System.currentTimeMillis());
    }

    private void ensureScheduler() {
        synchronized (RoomHealthMonitor.class) {
            if (scheduler != null && !scheduler.isShutdown()) {
                return;
            }
            scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "room-health");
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
            log.warn("房间健康检查执行异常：{}", e.getMessage());
        }
    }

    private synchronized void tick() {
        long now = System.currentTimeMillis();
        for (Entry entry : entries.values()) {
            // 同一轮内多条规则共用一份快照，避免反复读业务对象
            entry.invalidate();
            for (Slot slot : entry.slots) {
                if (!isEnabled(entry, slot)) {
                    continue;
                }
                long intervalMs = Math.max(MIN_INTERVAL_SECONDS, intervalSeconds(entry, slot)) * 1000L;
                if (now - slot.lastRunMs < intervalMs) {
                    continue;
                }
                slot.lastRunMs = now;
                runCheck(entry, slot, now);
            }
        }
    }

    private boolean isEnabled(Entry entry, Slot slot) {
        try {
            return slot.check.enabled(entry.setting);
        } catch (Exception e) {
            log.debug("健康检查 {} 开关读取失败：{}", slot.check.code(), e.getMessage());
            return false;
        }
    }

    private int intervalSeconds(Entry entry, Slot slot) {
        try {
            return slot.check.intervalSeconds(entry.setting);
        } catch (Exception e) {
            return (int) MIN_INTERVAL_SECONDS;
        }
    }

    private void runCheck(Entry entry, Slot slot, long now) {
        HealthSnapshot snapshot = entry.snapshot(now);
        if (snapshot == null) {
            return;
        }
        RoomHealthContext context = new RoomHealthContext(snapshot, entry.setting, entry.alert, entry.probe, now);
        try {
            slot.check.check(context);
        } catch (Exception e) {
            log.debug("健康检查 {} 跳过 {}：{}", slot.check.code(), entry.probe.key(), e.getMessage());
        }
    }

    /**
     * 一个房间的检查上下文：探针、配置、告警出口与各条规则的实例状态
     */
    private static final class Entry {
        final RoomHealthProbe probe;
        final Setting setting;
        final AlertService alert;
        final List<Slot> slots;
        HealthSnapshot cachedSnapshot;
        long cachedAt;

        Entry(RoomHealthProbe probe, Setting setting) {
            this.probe = probe;
            this.setting = setting;
            this.alert = new AlertService(setting);
            this.slots = Arrays.asList(
                    new Slot(new RecordingHealthCheck()),
                    new Slot(new DiskSpaceCheck()),
                    new Slot(new DanmakuConnectionCheck()),
                    new Slot(new ListenRefreshCheck())
            );
        }

        void invalidate() {
            cachedSnapshot = null;
            cachedAt = 0L;
        }

        HealthSnapshot snapshot(long now) {
            if (cachedSnapshot != null && cachedAt > 0) {
                return cachedSnapshot;
            }
            try {
                cachedSnapshot = probe.snapshot();
            } catch (Exception e) {
                cachedSnapshot = null;
            }
            cachedAt = now;
            return cachedSnapshot;
        }

        String checkCodes() {
            StringBuilder builder = new StringBuilder();
            for (Slot slot : slots) {
                if (builder.length() > 0) {
                    builder.append(',');
                }
                builder.append(slot.check.code());
            }
            return builder.toString();
        }
    }

    /**
     * 一条规则 + 它自己的检查节奏
     */
    private static final class Slot {
        final RoomHealthCheck check;
        long lastRunMs;

        Slot(RoomHealthCheck check) {
            this.check = check;
        }
    }
}
