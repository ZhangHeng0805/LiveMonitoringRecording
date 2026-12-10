package cn.zhangheng.record.alert;

import cn.zhangheng.record.bean.Setting;
import cn.zhangheng.storage.LiveStorage;
import cn.zhangheng.storage.bean.AlertRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: 统一告警出口：一个 {@link #send} 搞定「级别过滤 → 冷却去重 → 每日上限 → 多渠道并发推送 → 落库」。
 * <p>
 * 设计取舍：
 * <ul>
 *     <li>推送全部异步：息知/邮件/微信自动化都可能秒级阻塞，不能拖住监听线程；</li>
 *     <li>每个告警实例绑定一份 Setting：房间级的息知地址与全局渠道配置各推各的；</li>
 *     <li>按 notice.&lt;channel&gt;.types 把系统 / 监听 / 直播三类通知路由到各自订阅的渠道；</li>
 *     <li>同一「分类+类型+来源」在 notice.cooldownSec 内只推一次，避免录制反复异常刷屏；</li>
 *     <li>发送结果（哪个渠道成功、失败原因）落 SQLite 的 alert_log，历史页可追溯；</li>
 *     <li>任何异常都只写日志，绝不影响采集/录制主流程。</li>
 * </ul>
 */
public class AlertService {

    private static final Logger log = LoggerFactory.getLogger(AlertService.class);

    /** 直播通知：开播、下播 */
    public static final String LIVE_CATEGORY = NoticeType.LIVE.getDisplay();
    /** 监听通知：手动停止、监听异常退出、录制健康 */
    public static final String MONITOR_CATEGORY = NoticeType.MONITOR.getDisplay();
    /** 系统通知：磁盘不足、测试等宿主/程序级信息 */
    public static final String SYSTEM_CATEGORY = NoticeType.SYSTEM.getDisplay();
    /** 兼容旧调用方 */
    @Deprecated
    public static final String LIVING_CATEGORY = LIVE_CATEGORY;

    private static final ExecutorService SENDER = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "alert-sender");
        t.setDaemon(true);
        return t;
    });

    /** 进程级每日上限计数：按日期滚动 */
    private static final AtomicInteger DAILY_COUNT = new AtomicInteger();
    private static volatile String DAILY_KEY = "";

    /**
     * 进程级冷却表：所有房间、所有 AlertService 实例共用。
     * 循环模式下每场监听都会新建 MonitorMain/AlertService，实例级冷却表会被重置，
     * 反复告警的抑制实际不生效，因此必须放到进程级。
     */
    private static final Map<String, Long> LAST_SENT_MS = new ConcurrentHashMap<>();
    /** 冷却表清理节流：长期运行时不清理会随房间/告警码无限增长 */
    private static final long PRUNE_INTERVAL_MS = TimeUnit.MINUTES.toMillis(10);
    private static final long MIN_RETAIN_MS = TimeUnit.HOURS.toMillis(1);
    private static final AtomicLong LAST_PRUNE_MS = new AtomicLong();

    private final Setting setting;

    public AlertService(Setting setting) {
        this.setting = setting;
    }

    public Setting getSetting() {
        return setting;
    }

    /**
     * 发送一条告警（来源默认取应用名）
     */
    public boolean send(AlertLevel level, String category, String code, String title, String content) {
        return send(level, category, code, title, content, null);
    }

    /**
     * 发送一条告警
     *
     * @param level    级别
     * @param category 分类：直播通知 / 监听通知 / 系统通知（旧分类会自动归一）
     * @param code     去重键，例如 record-stall、disk-low
     * @param title    标题，建议带上房间名
     * @param content  正文，纯文本或轻量 markdown
     * @param source   来源，房间标识或机器名，可空
     * @return 是否真的进入了推送流程（被开关/级别/冷却/上限拦住返回 false）
     */
    public boolean send(AlertLevel level, String category, String code, String title, String content, String source) {
        return send(level, category, code, title, content, source, source);
    }

    /**
     * 发送一条告警（来源与冷却作用域分离）
     *
     * @param dedupSource 冷却去重作用域：同一个「分类+code+作用域」在冷却期内只推一次。
     *                    来源留空但需要按房间区分冷却时（如直播通知、监听停止）传入房间标识，
     *                    避免静态冷却表被所有房间互相压制；传 null 时退回 source。
     */
    public boolean send(AlertLevel level, String category, String code, String title, String content,
                        String source, String dedupSource) {
        if (setting == null) {
            return false;
        }
        if (!setting.isNoticeEnabled()) {
            log.debug("告警推送已关闭，仅记录日志：{} {}", category, title);
            return false;
        }
        NoticeType noticeType = NoticeType.fromCategory(category, code);
        String normalizedCategory = noticeType.getDisplay();
        AlertLevel min = AlertLevel.parse(setting.getNoticeMinLevel());
        if (!level.atLeast(min)) {
            log.debug("告警级别 {} 低于阈值 {}，不推送：{}", level, min, title);
            return false;
        }
        long now = System.currentTimeMillis();
        String scope = dedupSource == null ? source : dedupSource;
        String dedupKey = normalizedCategory + "|" + (code == null ? "" : code) + "|"
                + (scope == null ? "" : scope);
        long cooldownMs = Math.max(0, setting.getNoticeCooldownSec()) * 1000L;
        pruneCooldownTable(now, cooldownMs);
        Long last = LAST_SENT_MS.get(dedupKey);
        if (cooldownMs > 0 && last != null && now - last < cooldownMs) {
            log.debug("告警冷却中（剩余 {}s）：{}", (cooldownMs - (now - last)) / 1000, title);
            return false;
        }
        List<AlertChannel> channels = AlertChannels.resolve(setting);
        // 每个渠道按 notice.<channel>.types 订阅自己的通知类型
        channels.removeIf(channel -> !channel.types(setting).contains(noticeType));
        String body = buildBody(content, source, now);
        final String fTitle = "【" + level.getDisplay() + "】" + title;
        final String fCategory = normalizedCategory;
        final String fCode = code;
        final String fSource = source;

        if (channels.isEmpty()) {
            // 没有配置渠道时不占用每日推送配额，只做本地记录
            LAST_SENT_MS.put(dedupKey, now);
            log.info("告警（未配置推送渠道，仅本地记录）：{}\n{}", fTitle, body);
            persist(level, fCategory, fCode, fTitle, body, fSource, "本地日志");
            return false;
        }
        if (!takeDailyQuota(now)) {
            log.warn("告警每日上限 {} 条已用完，本条只记录不推送：{}", setting.getNoticeDailyLimit(), title);
            return false;
        }
        LAST_SENT_MS.put(dedupKey, now);
        SENDER.submit(() -> {
            List<String> results = AlertChannels.sendAll(setting, level, fTitle, body, channels);
            boolean ok = false;
            StringBuilder sb = new StringBuilder();
            for (String result : results) {
                if (sb.length() > 0) {
                    sb.append(", ");
                }
                sb.append(result);
                if (result.endsWith("成功")) {
                    ok = true;
                }
            }
            if (ok) {
                log.info("告警已推送[{}] {}", level, sb);
            } else {
                log.warn("告警推送全部失败 {}：{}", sb, fTitle);
            }
            persist(level, fCategory, fCode, fTitle, body, fSource, sb.toString());
        });
        return true;
    }

    /**
     * 立即同步发送（测试渠道用，忽略冷却与级别，但仍受总开关约束）
     */
    public List<String> sendTest(String title, String content) {
        if (setting == null || !setting.isNoticeEnabled()) {
            return Collections.singletonList("告警推送已关闭（notice.enabled=false）");
        }
        List<AlertChannel> channels = AlertChannels.resolve(setting);
        if (channels.isEmpty()) {
            return Collections.singletonList("未配置任何告警渠道");
        }
        String body = buildBody(content, "渠道连通性测试", System.currentTimeMillis());
        List<String> results = AlertChannels.sendAll(setting, AlertLevel.INFO, "【测试】" + title, body, channels);
        persist(AlertLevel.INFO, SYSTEM_CATEGORY, "test", "【测试】" + title, body, "本机", String.join(", ", results));
        return results;
    }

    /**
     * 当前配置与运行状态，供 /alert/status 展示
     */
    public Map<String, Object> status() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("enabled", setting != null && setting.isNoticeEnabled());
        map.put("minLevel", setting == null ? null : setting.getNoticeMinLevel());
        map.put("cooldownSec", setting == null ? 0 : setting.getNoticeCooldownSec());
        map.put("dailyLimit", setting == null ? 0 : setting.getNoticeDailyLimit());
        map.put("dailyUsed", DAILY_COUNT.get());
        map.put("channels", setting == null ? Collections.emptyMap() : AlertChannels.describe(setting));
        map.put("channelTypes", setting == null ? Collections.emptyMap() : AlertChannels.describeTypes(setting));
        List<String> active = new ArrayList<>();
        if (setting != null) {
            for (AlertChannel channel : AlertChannels.resolve(setting)) {
                active.add(channel.name());
            }
        }
        map.put("activeChannels", active);
        List<Map<String, Object>> recent = new ArrayList<>();
        LAST_SENT_MS.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                .limit(10)
                .forEach(e -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("key", e.getKey());
                    item.put("time", formatTime(e.getValue()));
                    recent.add(item);
                });
        map.put("recent", recent);
        return map;
    }

    private String buildBody(String content, String source, long now) {
        StringBuilder sb = new StringBuilder();
        if (content != null && !content.trim().isEmpty()) {
            sb.append(content.trim());
        }
        sb.append("\n\n—— ").append(source == null || source.trim().isEmpty()
                ? cn.zhangheng.record.bean.Constant.Application : source.trim());
        sb.append("  ").append(formatTime(now));
        return sb.toString();
    }

    private void persist(AlertLevel level, String category, String code, String title,
                         String content, String source, String channels) {
        try {
            LiveStorage store = LiveStorage.getInstance();
            if (store == null) {
                return;
            }
            AlertRecord record = new AlertRecord();
            record.setTs(System.currentTimeMillis());
            record.setLevel(level.name());
            record.setCategory(category);
            record.setCode(code);
            record.setSource(source);
            record.setTitle(title);
            record.setContent(content);
            record.setChannels(channels);
            record.setSuccess(channels != null && channels.contains("成功"));
            store.recordAlert(record);
        } catch (Exception e) {
            log.debug("告警落库失败：{}", e.getMessage());
        }
    }

    /**
     * 清理进程级冷却表：每 10 分钟最多一次，保留 max(冷却时长, 1 小时) 内的记录。
     * 表跨房间共用，不清理会随「房间数 × 告警码」无限增长。
     */
    private static void pruneCooldownTable(long now, long cooldownMs) {
        long lastPrune = LAST_PRUNE_MS.get();
        if (lastPrune != 0L && now - lastPrune < PRUNE_INTERVAL_MS) {
            return;
        }
        if (!LAST_PRUNE_MS.compareAndSet(lastPrune, now)) {
            return;
        }
        long retainMs = Math.max(cooldownMs, MIN_RETAIN_MS);
        LAST_SENT_MS.entrySet().removeIf(e -> now - e.getValue() > retainMs);
    }

    /**
     * 每日上限：跨日期自动清零；limit<=0 表示不限
     */
    private boolean takeDailyQuota(long now) {
        int limit = setting.getNoticeDailyLimit();
        if (limit <= 0) {
            return true;
        }
        String day = new SimpleDateFormat("yyyy-MM-dd").format(new Date(now));
        synchronized (DAILY_COUNT) {
            if (!day.equals(DAILY_KEY)) {
                DAILY_KEY = day;
                DAILY_COUNT.set(0);
            }
            if (DAILY_COUNT.get() >= limit) {
                return false;
            }
            DAILY_COUNT.incrementAndGet();
            return true;
        }
    }

    private static String formatTime(long ts) {
        return new SimpleDateFormat("MM-dd HH:mm:ss").format(new Date(ts));
    }
}
