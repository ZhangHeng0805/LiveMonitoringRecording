package cn.zhangheng.record.health;

import cn.hutool.core.util.StrUtil;
import cn.zhangheng.record.alert.AlertLevel;
import cn.zhangheng.record.alert.AlertService;
import cn.zhangheng.record.bean.Room;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 风控命中率统计与自动降频。
 * <p>
 * 原来只有弹幕健康检查，平台侧拦截只能从「抓取失败」的日志里人工翻，也没有任何自动收敛手段，
 * 于是被拦之后每个房间还在照原节奏继续敲，越敲越黑。这里把三件事补上：
 * <ol>
 *   <li><b>计数</b>：验证码页 / 空内容 / HTTP 403·429 / 风控文案，按分钟窗口统计，每分钟打一条汇总日志；</li>
 *   <li><b>房间级暂停</b>：同一个房间一分钟内命中 {@code ROOM_HIT_LIMIT} 次以上，暂停该房间的刷新
 *       {@code 5 分钟}，再犯翻倍（上限 {@code 20 分钟}），让平台先「忘记」这个房间；</li>
 *   <li><b>进程级降频</b>：所有房间一分钟合计命中 {@code GLOBAL_HIT_LIMIT} 次以上，说明出口 IP 或游客池
 *       整体被盯上了，所有房间轮询间隔临时 ×2 持续 3 分钟。</li>
 * </ol>
 * 统计是进程级的（同一出口 IP 的请求都在这个进程里），不需要落盘。
 *
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/12/12 星期六
 * @version: 1.0
 * @description: 风控命中统计 + 自动降频/暂停
 */
@Slf4j
public final class RiskControlMonitor {

    /** 命中类型 */
    public enum Kind {
        CAPTCHA("验证码页"),
        EMPTY_BODY("空内容"),
        HTTP_BLOCKED("HTTP拦截"),
        RISK_TEXT("风控文案");

        @Getter
        private final String label;

        Kind(String label) {
            this.label = label;
        }
    }

    /** 统计窗口：一分钟 */
    private static final long WINDOW_MS = 60_000L;
    /** 单房间一分钟内命中这么多次就暂停 */
    private static final int ROOM_HIT_LIMIT = 2;
    /** 单房间首次暂停时长 / 上限 */
    private static final long ROOM_COOL_BASE_MS = 5 * 60_000L;
    private static final long ROOM_COOL_MAX_MS = 20 * 60_000L;
    /** 房间长时间没再犯，暂停次数清零 */
    private static final long ROOM_STRIKE_RESET_MS = 30 * 60_000L;
    /**
     * 同一房间同一类型的去重窗口：一次页面抓取会被多处判定（导航、源码解析、接口兜底），
     * 这些都属于「同一次命中」，不能各记一笔把阈值刷满。
     */
    private static final long DEDUP_MS = 3_000L;
    /** 全进程一分钟合计命中阈值 → 降频 */
    private static final int GLOBAL_HIT_LIMIT = 10;
    private static final long SLOWDOWN_MS = 3 * 60_000L;
    private static final double SLOWDOWN_FACTOR = 2.0;

    private static long windowStart = 0L;
    private static int windowTotal = 0;
    private static final Map<Kind, Integer> WINDOW_BY_KIND = new EnumMap<>(Kind.class);
    private static final Map<String, Integer> WINDOW_BY_ROOM = new HashMap<>();
    /** 已经游标过的窗口（避免空窗口反复打印） */
    private static String lastSummary = "";

    /** 房间级暂停 */
    private static final Map<String, RoomCool> COOLS = new ConcurrentHashMap<>();
    /** room|kind -> 上次计数时间，用于同一次命中的去重 */
    private static final Map<String, Long> LAST_HIT = new ConcurrentHashMap<>();
    /** 进程级降频截止时间 */
    private static volatile long slowdownUntil = 0L;
    /** 降频是否处于「已告警未恢复」状态，用于只发一次降频/恢复通知 */
    private static volatile boolean slowdownAlerted = false;

    /**
     * 告警出口。由 {@link cn.zhangheng.record.service.RoomMonitor} 启动时注入：
     * 风控属于平台侧问题，走「监听通知」分类，和录制/弹幕异常同一个渠道，不额外加配置项。
     */
    private static volatile AlertService ALERT;

    /** 注入告警出口（可重复调用，多房间共用同一份 Setting 时等价） */
    public static void installAlert(AlertService service) {
        if (service != null) {
            ALERT = service;
        }
    }

    private RiskControlMonitor() {
    }

    /**
     * 记一次风控命中。命中点应该尽量少而准：平台明确返回验证码/空内容/403/429/风控文案的地方。
     *
     * @param platform 平台，可为 null
     * @param roomKey  房间 key，可为 null（接口类请求没有房间上下文时只计入全局）
     * @param kind     命中类型
     * @param detail   日志用的细节（URL、HTTP 码等），不要放 Cookie
     */
    public static void record(Room.Platform platform, String roomKey, Kind kind, String detail) {
        if (kind == null) {
            return;
        }
        long now = System.currentTimeMillis();
        String room = StrUtil.isBlank(roomKey)
                ? (platform == null ? "unknown" : platform.name())
                : roomKey;
        String dedupKey = room + "|" + kind.name();
        Long lastHit = LAST_HIT.get(dedupKey);
        if (lastHit != null && now - lastHit < DEDUP_MS) {
            log.debug("风控命中[{}] {} {} 与上一次同类型命中相隔很近，合并计数：{}", platform, room, kind.getLabel(), detail);
            return;
        }
        LAST_HIT.put(dedupKey, now);
        boolean roomPaused = false;
        boolean slowdownStarted = false;
        int roomHits = 0;
        synchronized (RiskControlMonitor.class) {
            rollWindow(now);
            windowTotal++;
            WINDOW_BY_KIND.merge(kind, 1, Integer::sum);
            WINDOW_BY_ROOM.merge(room, 1, Integer::sum);

            roomHits = WINDOW_BY_ROOM.get(room);
            if (roomHits >= ROOM_HIT_LIMIT) {
                roomPaused = strike(room, now, kind);
            }
            if (windowTotal >= GLOBAL_HIT_LIMIT && now >= slowdownUntil) {
                slowdownUntil = now + SLOWDOWN_MS;
                slowdownAlerted = true;
                slowdownStarted = true;
                log.warn("风控命中密度过高：60 秒内 {} 次（{}），进入降频模式 {} 分钟，所有房间轮询间隔 ×{}",
                        windowTotal, windowDetail(), SLOWDOWN_MS / 60_000L, SLOWDOWN_FACTOR);
            }
        }
        log.warn("风控命中[{}] {} {}：{}", platform, room, kind.getLabel(), detail);
        if (roomPaused) {
            alertRoomPaused(room, roomHits, kind);
        }
        if (slowdownStarted) {
            alertSlowdown();
        }
    }

    /** 房间刚进入暂停：早于下一轮刷新就把消息发出去，运维不用等日志翻页 */
    private static void alertRoomPaused(String roomKey, int hits, Kind kind) {
        RoomCool cool = COOLS.get(roomKey);
        long coolMs = cool == null ? 0L : cool.until - System.currentTimeMillis();
        long minutes = Math.max(1L, Math.round(coolMs / 60_000.0));
        alert(AlertLevel.WARN, "risk-room-paused", "直播间被风控暂停 · " + roomKey,
                "直播间 " + roomKey + " 在 1 分钟内被平台风控命中 " + hits + " 次"
                        + "（最近一次：" + kind.getLabel() + "），已暂停该房间的刷新 " + minutes + " 分钟。\n"
                        + "暂停期内不再向平台发请求，录制中的流与弹幕连接不受影响。\n"
                        + "本分钟风控统计：" + summary() + "\n"
                        + "建议：暂停结束后如果立刻又被拦，说明该出口 IP 或游客身份被盯上了，"
                        + "可先降低 monitor.delayIntervalSec，或减少同时在监听的房间数。",
                roomKey);
    }

    /** 全进程降频：一次事件只推一条，不按房间重复 */
    private static void alertSlowdown() {
        alert(AlertLevel.WARN, "risk-slowdown", "风控命中率过高，已全局降频",
                "最近 60 秒内风控命中达到阈值，已把所有房间的轮询间隔放慢到 " + SLOWDOWN_FACTOR + " 倍，"
                        + "持续 " + (SLOWDOWN_MS / 60_000L) + " 分钟。\n"
                        + "本分钟风控统计：" + summary() + "\n"
                        + "建议：这不是单个房间的问题，通常是出口 IP 请求密度过高；"
                        + "必要时临时减少监听房间或调大 monitor.delayIntervalSec。",
                "risk-slowdown");
    }

    /** 统一出口：告警失败绝不能影响采集主流程 */
    private static void alert(AlertLevel level, String code, String title, String content, String source) {
        AlertService service = ALERT;
        if (service == null) {
            return;
        }
        try {
            service.send(level, AlertService.MONITOR_CATEGORY, code, title, content, source);
        } catch (Exception e) {
            log.debug("风控告警推送失败（{}）：{}", code, e.getMessage());
        }
    }

    /**
     * 本轮是否应该跳过这个房间的请求。
     */
    public static Gate gate(String roomKey) {
        if (StrUtil.isBlank(roomKey)) {
            return Gate.OK;
        }
        RoomCool cool = COOLS.get(roomKey);
        if (cool == null) {
            return Gate.OK;
        }
        long now = System.currentTimeMillis();
        if (cool.until <= now) {
            // 冷却结束：保留 strike 计数用于「再犯翻倍」，太久没犯就清零
            if (now - cool.lastHitAt >= ROOM_STRIKE_RESET_MS) {
                cool.strikes = 0;
            }
            if (cool.alerted) {
                cool.alerted = false;
                alert(AlertLevel.INFO, "risk-room-recovered", "直播间风控暂停结束 · " + roomKey,
                        "直播间 " + roomKey + " 的风控暂停已结束，恢复按正常间隔刷新。\n"
                                + "累计暂停次数：" + cool.strikes + " 次（再次被拦会按翻倍时长处理）。\n"
                                + "当前风控统计：" + summary(),
                        roomKey);
            }
            return Gate.OK;
        }
        long remainSec = (cool.until - now + 999L) / 1000L;
        return new Gate(true, remainSec, cool.reason);
    }

    /**
     * 进程级降频倍率：命中过密时所有房间一起放慢。
     */
    public static double slowdownFactor() {
        if (System.currentTimeMillis() >= slowdownUntil) {
            if (slowdownAlerted) {
                slowdownAlerted = false;
                alert(AlertLevel.INFO, "risk-slowdown-recovered", "风控全局降频结束",
                        "全局降频已结束，所有房间恢复原轮询间隔。\n"
                                + "当前风控统计：" + summary()
                                + "\n如果短时间内再次进入降频，建议直接调大 monitor.delayIntervalSec 或减少房间数。",
                        "risk-slowdown");
            }
            return 1.0;
        }
        return SLOWDOWN_FACTOR;
    }

    /** 汇总，日志/面板/JMX 排查用 */
    public static synchronized String summary() {
        rollWindow(System.currentTimeMillis());
        StringBuilder sb = new StringBuilder();
        sb.append("本分钟命中 ").append(windowTotal).append(" 次（").append(windowDetail()).append("）");
        sb.append("，降频中：").append(System.currentTimeMillis() < slowdownUntil ? "是" : "否");
        if (!COOLS.isEmpty()) {
            sb.append("，暂停房间：");
            long now = System.currentTimeMillis();
            List<String> parts = new ArrayList<>();
            for (Map.Entry<String, RoomCool> entry : COOLS.entrySet()) {
                long remain = entry.getValue().until - now;
                if (remain > 0) {
                    parts.add(entry.getKey() + "(" + (remain / 1000L) + "s)");
                }
            }
            sb.append(parts.isEmpty() ? "无" : String.join("，", parts));
        }
        return sb.toString();
    }

    /** 房间暂停：第一次 5 分钟，再犯翻倍到上限 20 分钟。返回 true 表示这次是新进入暂停（需要告警） */
    private static boolean strike(String roomKey, long now, Kind kind) {
        RoomCool cool = COOLS.computeIfAbsent(roomKey, k -> new RoomCool());
        cool.lastHitAt = now;
        if (cool.until > now) {
            // 已经在暂停中，不重复叠加时长，只更新原因
            cool.reason = kind.getLabel();
            return false;
        }
        cool.strikes++;
        long coolMs = ROOM_COOL_BASE_MS << Math.min(cool.strikes - 1, 2);
        if (coolMs > ROOM_COOL_MAX_MS) {
            coolMs = ROOM_COOL_MAX_MS;
        }
        cool.until = now + coolMs;
        cool.reason = kind.getLabel();
        cool.alerted = true;
        log.warn("直播间[{}]1 分钟内风控命中 {} 次（{}），暂停刷新 {} 分钟",
                roomKey, WINDOW_BY_ROOM.get(roomKey), kind.getLabel(), coolMs / 60_000L);
        return true;
    }

    /** 跨窗口时把上一分钟的汇总打出来，然后清零 */
    private static void rollWindow(long now) {
        if (windowStart == 0L) {
            windowStart = now;
            return;
        }
        if (now - windowStart < WINDOW_MS) {
            return;
        }
        if (windowTotal > 0) {
            String summary = "风控统计：60 秒内命中 " + windowTotal + " 次（" + windowDetail() + "），"
                    + (now < slowdownUntil ? "降频中" : "正常");
            if (!summary.equals(lastSummary)) {
                log.warn(summary);
                lastSummary = summary;
            }
        }
        windowStart = now;
        windowTotal = 0;
        WINDOW_BY_KIND.clear();
        WINDOW_BY_ROOM.clear();
    }

    private static String windowDetail() {
        StringBuilder sb = new StringBuilder();
        for (Kind kind : Kind.values()) {
            if (sb.length() > 0) {
                sb.append(" / ");
            }
            sb.append(kind.getLabel()).append(" ").append(WINDOW_BY_KIND.getOrDefault(kind, 0));
        }
        return sb.toString();
    }

    /** 门禁结果 */
    public static final class Gate {
        public static final Gate OK = new Gate(false, 0L, null);
        @Getter
        private final boolean skip;
        @Getter
        private final long remainSec;
        @Getter
        private final String reason;

        private Gate(boolean skip, long remainSec, String reason) {
            this.skip = skip;
            this.remainSec = remainSec;
            this.reason = reason;
        }
    }

    private static final class RoomCool {
        private volatile long until;
        private volatile long lastHitAt;
        private volatile int strikes;
        private volatile String reason = "";
        /** 本次暂停是否已经发过告警，用于恢复时补一条通知 */
        private volatile boolean alerted;
    }
}
