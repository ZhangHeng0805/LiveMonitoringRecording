package cn.zhangheng.record.health;

import cn.hutool.core.util.StrUtil;
import cn.zhangheng.record.alert.AlertLevel;
import cn.zhangheng.record.alert.AlertService;
import cn.zhangheng.record.bean.Room;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 风控命中统计与自动退避。
 * <p>
 * 平台侧拦截以前只能从「抓取失败」的日志里人工翻，也没有任何自动收敛手段。
 * 这里按两个层级收敛，两级的判定口径都<b>不依赖时间窗口里的绝对次数</b>——
 * 每个房间的 {@code monitor.delayIntervalSec} 可以不一样，同一个「每分钟 N 次」对 30 秒一轮和 3 分钟一轮的房间完全是两回事：
 * <ol>
 *   <li><b>房间级：连续被拦</b>——按「连续多少轮刷新被风控命中」判定，与频率无关。
 *       验证码权重 2，空内容 / HTTP 拦截 / 风控文案权重 1，累计满 {@code ROOM_STREAK_LIMIT}
 *       就暂停这个房间刷新 {@code 5 分钟}，再犯翻倍（上限 {@code 20 分钟}）；
 *       任意一轮刷新没被拦就把连续分清零。</li>
 *   <li><b>平台级：拦截比例</b>——每个平台维护最近 {@code PLATFORM_WINDOW} 轮刷新的命中/未命中记录，
 *       样本足够且命中率超过 {@code PLATFORM_BLOCK_RATIO} 时，把该平台所有房间的间隔放慢，
 *       持续 {@code PLATFORM_SLOWDOWN_MS}。比率与频率无关，快房间贡献的样本多、慢房间少，但比例可比。</li>
 * </ol>
 * 另外保留一个分钟级计数窗口，只用于日志观测（每分钟一条汇总），不再参与任何判定。
 * 统计是进程级的，不需要落盘。
 *
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/12/12 星期六
 * @version: 2.0
 * @description: 风控命中统计 + 房间级连续拦截暂停 + 平台级比例降频
 */
@Slf4j
public final class RiskControlMonitor {

    /** 命中类型；weight 是房间级「连续被拦」的累计权重 */
    public enum Kind {
        CAPTCHA("验证码页", 2),
        EMPTY_BODY("空内容", 1),
        HTTP_BLOCKED("HTTP拦截", 1),
        RISK_TEXT("风控文案", 1);

        @Getter
        private final String label;
        @Getter
        private final int weight;

        Kind(String label, int weight) {
            this.label = label;
            this.weight = weight;
        }
    }

    // ---------------------------------------------------------------- 房间级：连续被拦

    /** 连续被拦的累计权重达到这个值就暂停该房间（验证码算 2，其余算 1） */
    private static final int ROOM_STREAK_LIMIT = 3;
    /** 单房间首次暂停时长 / 上限 */
    private static final long ROOM_COOL_BASE_MS = 5 * 60_000L;
    private static final long ROOM_COOL_MAX_MS = 20 * 60_000L;
    /** 房间长时间没再犯，暂停次数与连续分清零 */
    private static final long ROOM_STRIKE_RESET_MS = 30 * 60_000L;
    /**
     * 同一房间同一类型的去重窗口：一次页面抓取会被多处判定（导航、源码解析、接口兜底），
     * 这些都属于「同一次命中」，不能各记一笔把连续分刷满。
     */
    private static final long DEDUP_MS = 3_000L;

    // ---------------------------------------------------------------- 平台级：拦截比例

    /** 每个平台保留最近多少轮刷新的结果 */
    private static final int PLATFORM_WINDOW = 40;
    /** 样本不足这么多轮时不做判定，避免刚启动就误降频 */
    private static final int PLATFORM_SAMPLE_MIN = 12;
    /** 窗口内命中比例超过该值即降频 */
    private static final double PLATFORM_BLOCK_RATIO = 0.5;
    private static final long PLATFORM_SLOWDOWN_MS = 5 * 60_000L;
    private static final double PLATFORM_SLOWDOWN_FACTOR = 2.0;

    // ---------------------------------------------------------------- 观测用分钟窗口

    private static final long WINDOW_MS = 60_000L;
    private static long windowStart = 0L;
    private static int windowTotal = 0;
    private static final Map<Kind, Integer> WINDOW_BY_KIND = new EnumMap<>(Kind.class);
    private static final Map<String, Integer> WINDOW_BY_ROOM = new HashMap<>();
    /** 已经打过的窗口汇总（避免同样的内容反复打印） */
    private static String lastSummary = "";

    /** 房间级暂停状态 */
    private static final Map<String, RoomCool> COOLS = new ConcurrentHashMap<>();
    /** 房间最近一次命中的时间，由 finishRound 判断「这一轮是否被拦」 */
    private static final Map<String, Long> ROOM_LAST_HIT = new ConcurrentHashMap<>();
    /** room|kind -> 上次计数时间，用于同一次命中的去重 */
    private static final Map<String, Long> LAST_HIT = new ConcurrentHashMap<>();
    /** 平台级滑动窗口 */
    private static final Map<Room.Platform, PlatformWindow> PLATFORM_WINDOWS = new ConcurrentHashMap<>();
    /** 平台级降频状态 */
    private static final Map<Room.Platform, PlatformCool> PLATFORM_COOLS = new ConcurrentHashMap<>();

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
     * @param roomKey  房间 key，可为 null（接口类请求没有房间上下文时只计数，不参与房间级判定）
     * @param kind     命中类型
     * @param detail   日志用的细节（URL、HTTP 码等），不要放 Cookie
     */
    public static void record(Room.Platform platform, String roomKey, Kind kind, String detail) {
        if (kind == null) {
            return;
        }
        long now = System.currentTimeMillis();
        boolean hasRoom = !StrUtil.isBlank(roomKey);
        String room = hasRoom ? roomKey : (platform == null ? "unknown" : platform.name());
        String dedupKey = room + "|" + kind.name();
        Long lastHit = LAST_HIT.get(dedupKey);
        if (lastHit != null && now - lastHit < DEDUP_MS) {
            log.debug("风控命中[{}] {} {} 与上一次同类型命中相隔很近，合并计数：{}", platform, room, kind.getLabel(), detail);
            return;
        }
        LAST_HIT.put(dedupKey, now);
        boolean roomPaused = false;
        int streak = 0;
        synchronized (RiskControlMonitor.class) {
            rollWindow(now);
            windowTotal++;
            WINDOW_BY_KIND.merge(kind, 1, Integer::sum);
            WINDOW_BY_ROOM.merge(room, 1, Integer::sum);

            if (hasRoom) {
                ROOM_LAST_HIT.put(room, now);
                RoomCool cool = COOLS.computeIfAbsent(room, k -> new RoomCool());
                cool.lastHitAt = now;
                // 暂停中不再累加，恢复后重新从 0 计
                if (cool.until <= now) {
                    cool.consecutive += kind.getWeight();
                    if (cool.consecutive >= ROOM_STREAK_LIMIT) {
                        roomPaused = strike(room, now, kind);
                        streak = cool.streakHits;
                    }
                }
            }
        }
        log.warn("风控命中[{}] {} {}：{}", platform, room, kind.getLabel(), detail);
        if (roomPaused) {
            alertRoomPaused(room, streak, kind);
        }
    }

    /**
     * 一轮刷新结束时调用（<b>必须</b>由 RoomMonitor 在每轮 refresh 之后调，被门禁跳过的轮次不要调）。
     * <p>
     * 用「本轮开始时间」判断这一轮有没有命中过风控：
     * <ul>
     *     <li>没有命中 → 房间连续分清零，平台窗口记一次成功；</li>
     *     <li>有命中 → 保留连续分（record 里已累加），平台窗口记一次拦截。</li>
     * </ul>
     * 平台窗口样本足够且拦截比例过高时，对该平台所有房间降频。
     *
     * @param roomKey      房间 key
     * @param platform     平台
     * @param roundStartMs 本轮刷新开始的时间戳
     */
    public static void finishRound(String roomKey, Room.Platform platform, long roundStartMs) {
        if (platform == null || StrUtil.isBlank(roomKey)) {
            return;
        }
        Long lastHit = ROOM_LAST_HIT.get(roomKey);
        // 严格大于：命中与 roundStart 落在同一毫秒时按「不在本轮」算，宁可少记一次拦截，也不要凭空续上连续分
        boolean blocked = lastHit != null && lastHit > roundStartMs;
        boolean slowdownStarted = false;
        double ratio = 0D;
        int samples = 0;
        synchronized (RiskControlMonitor.class) {
            PlatformWindow window = PLATFORM_WINDOWS.computeIfAbsent(platform, k -> new PlatformWindow(PLATFORM_WINDOW));
            window.add(blocked);
            if (!blocked) {
                RoomCool cool = COOLS.get(roomKey);
                if (cool != null) {
                    cool.consecutive = 0;
                }
            }
            long now = System.currentTimeMillis();
            PlatformCool cool = PLATFORM_COOLS.computeIfAbsent(platform, k -> new PlatformCool());
            if (now >= cool.until && window.size() >= PLATFORM_SAMPLE_MIN) {
                double r = window.ratio();
                if (r >= PLATFORM_BLOCK_RATIO) {
                    cool.until = now + PLATFORM_SLOWDOWN_MS;
                    cool.alerted = true;
                    cool.lastRatio = r;
                    cool.samples = window.size();
                    slowdownStarted = true;
                    ratio = r;
                    samples = window.size();
                    log.warn("平台[{}] 最近 {} 轮刷新中 {} 轮被风控拦截，进入平台级降频 {} 分钟，间隔 ×{}",
                            platform.getName(), samples, Math.round(r * samples),
                            PLATFORM_SLOWDOWN_MS / 60_000L, PLATFORM_SLOWDOWN_FACTOR);
                }
            }
        }
        if (slowdownStarted) {
            alertPlatformSlowdown(platform, ratio, samples);
        }
    }

    /** 房间刚进入暂停：早于下一轮刷新就把消息发出去，运维不用等日志翻页 */
    private static void alertRoomPaused(String roomKey, int hits, Kind kind) {
        RoomCool cool = COOLS.get(roomKey);
        long coolMs = cool == null ? 0L : cool.until - System.currentTimeMillis();
        long minutes = Math.max(1L, Math.round(coolMs / 60_000.0));
        alert(AlertLevel.WARN, "risk-room-paused", "直播间被风控暂停 · " + roomKey,
                "直播间 " + roomKey + " 连续 " + hits + " 轮刷新被平台风控拦截"
                        + "（最近一次：" + kind.getLabel() + "），已暂停该房间的刷新 " + minutes + " 分钟。\n"
                        + "判定口径是「连续被拦」而不是单位时间次数，和本房间的 monitor.delayIntervalSec 无关；"
                        + "暂停结束后只要有一轮刷新正常就会清零重新计。\n"
                        + "暂停期内不再向平台发请求，录制中的流与弹幕连接不受影响。\n"
                        + "当前风控统计：" + summary() + "\n"
                        + "建议：暂停结束后如果立刻又被拦，说明该出口 IP 或游客身份被盯上了，"
                        + "可先调大这个房间的 monitor.delayIntervalSec，或减少同时在监听的房间数。",
                roomKey);
    }

    /** 平台级降频：一个平台一次事件只推一条，不按房间重复 */
    private static void alertPlatformSlowdown(Room.Platform platform, double ratio, int samples) {
        int blocked = (int) Math.round(ratio * samples);
        alert(AlertLevel.WARN, "risk-slowdown-" + platform.name(), "平台风控命中率过高，已降频 · " + platform.getName(),
                "平台 " + platform.getName() + " 最近 " + samples + " 轮刷新中有 " + blocked + " 轮被风控拦截"
                        + "（" + Math.round(ratio * 100) + "%），已把该平台所有房间的轮询间隔放慢到 "
                        + PLATFORM_SLOWDOWN_FACTOR + " 倍，持续 " + (PLATFORM_SLOWDOWN_MS / 60_000L) + " 分钟。\n"
                        + "判定用的是拦截比例，不是每分钟命中次数，所以各房间间隔不一致也不会被快房间带偏。\n"
                        + "当前风控统计：" + summary() + "\n"
                        + "建议：这已经不是单个房间的问题，通常是出口 IP 被这个平台盯上了；"
                        + "必要时临时减少该平台的监听房间数。",
                "risk-slowdown-" + platform.name());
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
     * 平台级降频倍率：该平台最近刷新里拦截比例过高时放慢。
     * 不同平台互不影响，抖音被降频不会拖累快手。
     */
    public static double slowdownFactor(Room.Platform platform) {
        if (platform == null) {
            return 1.0;
        }
        PlatformCool cool = PLATFORM_COOLS.get(platform);
        if (cool == null) {
            return 1.0;
        }
        long now = System.currentTimeMillis();
        if (now >= cool.until) {
            if (cool.alerted) {
                cool.alerted = false;
                alert(AlertLevel.INFO, "risk-slowdown-recovered-" + platform.name(),
                        "平台风控降频结束 · " + platform.getName(),
                        "平台 " + platform.getName() + " 的降频已结束，该平台房间恢复原轮询间隔。\n"
                                + "当前风控统计：" + summary()
                                + "\n如果短时间内再次降频，建议直接调大该平台房间的 monitor.delayIntervalSec 或减少房间数。",
                        "risk-slowdown-" + platform.name());
            }
            return 1.0;
        }
        return PLATFORM_SLOWDOWN_FACTOR;
    }

    /**
     * 面板用：单个房间当前的风控暂停状态。
     * <p>
     * 只读，<b>不会</b>像 {@link #gate(String)} 那样顺手发「暂停结束」告警——
     * 面板每 30 秒轮询一次，不能让它改变业务状态。
     *
     * @param roomKey 房间 key
     * @return paused / remainSec / untilMs / reason / strikes / consecutive，未命中过风控时全为默认值
     */
    public static Map<String, Object> roomRisk(String roomKey) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("paused", false);
        item.put("remainSec", 0L);
        item.put("untilMs", 0L);
        item.put("reason", "");
        item.put("strikes", 0);
        item.put("consecutive", 0);
        RoomCool cool = StrUtil.isBlank(roomKey) ? null : COOLS.get(roomKey);
        if (cool == null) {
            return item;
        }
        item.put("strikes", cool.strikes);
        item.put("consecutive", cool.consecutive);
        long remain = cool.until - System.currentTimeMillis();
        if (remain > 0) {
            item.put("paused", true);
            item.put("remainSec", (remain + 999L) / 1000L);
            item.put("untilMs", cool.until);
            item.put("reason", cool.reason);
        }
        return item;
    }

    /**
     * 面板用：平台级拦截比例与降频状态、当前暂停房间列表。
     * <p>
     * 纯只读快照，复用 {@link #summary()} 的口径，不触发任何告警或状态变更。
     *
     * @return platforms（按降频中优先）、pausedRooms、threshold/factor 等展示用常量
     */
    public static synchronized Map<String, Object> snapshot() {
        long now = System.currentTimeMillis();
        Map<String, Object> data = new LinkedHashMap<>();
        List<Map<String, Object>> platforms = new ArrayList<>();
        for (Map.Entry<Room.Platform, PlatformWindow> entry : PLATFORM_WINDOWS.entrySet()) {
            PlatformWindow window = entry.getValue();
            if (window.size() <= 0) {
                continue;
            }
            PlatformCool cool = PLATFORM_COOLS.get(entry.getKey());
            long remain = cool == null ? 0L : cool.until - now;
            boolean slowed = remain > 0;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("platform", entry.getKey().name());
            item.put("name", entry.getKey().getName());
            item.put("blocked", window.blocked());
            item.put("samples", window.size());
            item.put("ratio", Math.round(window.ratio() * 1000D) / 1000D);
            item.put("sampleMin", PLATFORM_SAMPLE_MIN);
            item.put("window", PLATFORM_WINDOW);
            item.put("slowdown", slowed);
            item.put("slowdownRemainSec", slowed ? (remain + 999L) / 1000L : 0L);
            item.put("slowdownUntilMs", slowed ? cool.until : 0L);
            item.put("slowdownFactor", slowed ? PLATFORM_SLOWDOWN_FACTOR : 1.0D);
            platforms.add(item);
        }
        platforms.sort(Comparator
                .comparing((Map<String, Object> m) -> !((Boolean) m.get("slowdown")))
                .thenComparing(m -> String.valueOf(m.get("name"))));

        List<Map<String, Object>> pausedRooms = new ArrayList<>();
        for (Map.Entry<String, RoomCool> entry : COOLS.entrySet()) {
            long remain = entry.getValue().until - now;
            if (remain <= 0) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", entry.getKey());
            item.put("remainSec", (remain + 999L) / 1000L);
            item.put("untilMs", entry.getValue().until);
            item.put("reason", entry.getValue().reason);
            item.put("strikes", entry.getValue().strikes);
            pausedRooms.add(item);
        }
        pausedRooms.sort(Comparator.comparingLong((Map<String, Object> m) -> (Long) m.get("remainSec")).reversed());

        data.put("platforms", platforms);
        data.put("pausedRooms", pausedRooms);
        data.put("roomStreakLimit", ROOM_STREAK_LIMIT);
        data.put("roomCoolBaseSec", ROOM_COOL_BASE_MS / 1000L);
        data.put("roomCoolMaxSec", ROOM_COOL_MAX_MS / 1000L);
        data.put("platformBlockRatio", PLATFORM_BLOCK_RATIO);
        data.put("platformSlowdownFactor", PLATFORM_SLOWDOWN_FACTOR);
        data.put("minuteHits", windowTotal);
        return data;
    }

    /** 汇总，日志/面板/JMX 排查用 */
    public static synchronized String summary() {
        rollWindow(System.currentTimeMillis());
        StringBuilder sb = new StringBuilder();
        sb.append("本分钟命中 ").append(windowTotal).append(" 次（").append(windowDetail()).append("）");

        long now = System.currentTimeMillis();
        List<String> platforms = new ArrayList<>();
        for (Map.Entry<Room.Platform, PlatformWindow> entry : PLATFORM_WINDOWS.entrySet()) {
            PlatformWindow window = entry.getValue();
            if (window.size() <= 0) {
                continue;
            }
            PlatformCool cool = PLATFORM_COOLS.get(entry.getKey());
            boolean slowed = cool != null && cool.until > now;
            platforms.add(entry.getKey().getName() + " " + window.blocked() + "/" + window.size()
                    + (slowed ? "（降频中，剩余 " + ((cool.until - now + 999L) / 1000L) + "s）" : ""));
        }
        sb.append("，平台拦截比例：").append(platforms.isEmpty() ? "无" : String.join("，", platforms));

        if (!COOLS.isEmpty()) {
            List<String> parts = new ArrayList<>();
            for (Map.Entry<String, RoomCool> entry : COOLS.entrySet()) {
                long remain = entry.getValue().until - now;
                if (remain > 0) {
                    parts.add(entry.getKey() + "(" + (remain / 1000L) + "s)");
                }
            }
            if (!parts.isEmpty()) {
                sb.append("，暂停房间：").append(String.join("，", parts));
            }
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
        cool.streakHits = cool.consecutive;
        cool.consecutive = 0;
        cool.strikes++;
        long coolMs = ROOM_COOL_BASE_MS << Math.min(cool.strikes - 1, 2);
        if (coolMs > ROOM_COOL_MAX_MS) {
            coolMs = ROOM_COOL_MAX_MS;
        }
        cool.until = now + coolMs;
        cool.reason = kind.getLabel();
        cool.alerted = true;
        log.warn("直播间[{}] 连续 {} 轮刷新被风控拦截（最近一次：{}），暂停刷新 {} 分钟",
                roomKey, cool.streakHits, kind.getLabel(), coolMs / 60_000L);
        return true;
    }

    /** 跨窗口时把上一分钟的汇总打出来，然后清零（仅观测，不参与判定） */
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
                    + "平台拦截比例 " + platformRatioDetail();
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

    private static String platformRatioDetail() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<Room.Platform, PlatformWindow> entry : PLATFORM_WINDOWS.entrySet()) {
            PlatformWindow window = entry.getValue();
            if (window.size() <= 0) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(" / ");
            }
            sb.append(entry.getKey().getName()).append(" ")
                    .append(window.blocked()).append("/").append(window.size());
        }
        return sb.length() == 0 ? "无样本" : sb.toString();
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
        /** 触发本次暂停时的连续分，只用于告警文案 */
        private volatile int streakHits;
        /** 当前连续被拦的累计权重 */
        private volatile int consecutive;
        private volatile String reason = "";
        /** 本次暂停是否已经发过告警，用于恢复时补一条通知 */
        private volatile boolean alerted;
    }

    private static final class PlatformCool {
        private volatile long until;
        private volatile boolean alerted;
        private volatile double lastRatio;
        private volatile int samples;
    }

    /**
     * 平台级滑动窗口：只保留最近 size 轮刷新结果。
     * 所有读写都在 {@code synchronized (RiskControlMonitor.class)} 里，自身不加锁。
     */
    private static final class PlatformWindow {
        private final boolean[] flags;
        private int index;
        private int count;
        private int blockedCount;

        PlatformWindow(int size) {
            this.flags = new boolean[size];
        }

        void add(boolean blocked) {
            if (count == flags.length) {
                if (flags[index]) {
                    blockedCount--;
                }
            } else {
                count++;
            }
            flags[index] = blocked;
            if (blocked) {
                blockedCount++;
            }
            index = (index + 1) % flags.length;
        }

        int size() {
            return count;
        }

        int blocked() {
            return blockedCount;
        }

        double ratio() {
            return count == 0 ? 0D : (double) blockedCount / count;
        }
    }
}
