package cn.zhangheng.kuaishou.service;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.zhangheng.common.util.TimeSleepUtil;
import cn.zhangheng.kuaishou.bean.KuaiShouRoom;
import cn.zhangheng.kuaishou.websocket.KuaiShouPlaywrightStatsService;
import cn.zhangheng.record.health.DanmakuHealthSnapshot;
import cn.zhangheng.record.subtitle.AssGenerator;
import cn.zhangheng.record.util.LogUtil;
import com.zhangheng.util.TimeUtil;
import lombok.extern.slf4j.Slf4j;
import tech.ordinaryroad.live.chat.client.codec.kuaishou.protobuf.WebCommentFeedOuterClass.WebCommentFeed;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 快手直播弹幕记录服务。
 *
 * <p>快手游客页面并不是通过公开的 WebSocket 接口拿弹幕，而是由页面请求包装器带上反爬参数后，
 * 轮询 {@code POST /live_api/liveroom/recall}，返回的 base64 feed 解码后就是评论弹幕。
 * 这里按同样方式轮询，避免直接调用 {@code websocketinfo} 被返回 result=2 / 滑块验证。</p>
 *
 * <p>聊天内容写入「聊天弹幕.log」，连接状态写入「弹幕日志.log」，停止时把聊天弹幕转成 ASS 字幕。
 * 快手页面没有稳定公开的房间在线人数字段，因此这里不再用游戏分类热度冒充在线人数。</p>
 */
@Slf4j
public class KuaiShouSubtitleService {
    /** 页面轮询间隔，和快手网页的聊天刷新节奏接近；实际请求还会经过 KuaiShouService 的 1.5 秒全局限速 */
    private static final long POLL_INTERVAL_MS = 3000L;
    /**
     * 去重窗口：原来攒到 3000 条就整体 clear，之后同一条弹幕再次出现会被当成新弹幕重复写入。
     * 现在改成有界 LRU，超限只淘汰最老的 1/10，基线一直保留。
     */
    private static final int MAX_SEEN_IDS = 5000;
    /** 超过这个时间没拿到 recall 正常响应，就认为轮询已经假死 */
    private static final long CONNECT_STALE_MS = TimeUnit.SECONDS.toMillis(90);
    /** 假死重连的最小间隔，避免健康检查每个周期都重建线程 */
    private static final long RECONNECT_MIN_INTERVAL_MS = TimeUnit.MINUTES.toMillis(3);

    private final KuaiShouService service;
    private final KuaiShouRoom room;
    private final KuaiShouPlaywrightStatsService statsService;
    private volatile Thread pollThread;
    private volatile boolean running;
    private LogUtil subtitleLog;
    private LogUtil chatLog;
    /** 当前 liveStreamId 对应的轮询游标；断流重开后 liveStreamId 变化，必须重置游标与去重基线 */
    private String cursorStreamId;
    private JSONObject cursorMap = new JSONObject().set("1", 0).set("2", 0);
    private final Set<String> seenCommentIds = new LinkedHashSet<>();
    private boolean firstBatch = true;
    /** 轮询代次：重连/停止时自增，旧线程看到代次变化就退出，避免两路线程同时写日志 */
    private volatile int generation = 0;
    /** 本场次是否应保持弹幕轮询：startSubtitle 成功后置真，stopSubtitle 后置假，供健康检查判断 */
    private volatile boolean expected;
    /** 本轮轮询的启动时间，0 表示还没启动过 */
    private volatile long startedAtMs;
    /** 最近一次成功拿到轮询响应的时间，0 表示还没成功过 */
    private volatile long lastActiveMs;
    /** 累计重连次数，供面板展示 */
    private volatile int reconnectCount;
    /** 上次自动重连时间 */
    private volatile long lastReconnectAt;
    /** 因风控/缺少 liveStreamId 启动失败后的补启动任务是否已排队 */
    private final AtomicBoolean startRetryScheduled = new AtomicBoolean(false);
    /** 是否还有一次延迟补启动在等待（用于补启动线程判断，不影响健康状态） */
    private volatile boolean pendingStart;
    /** 本场写入的弹幕条数 */
    private volatile int messageCount;

    public KuaiShouSubtitleService(KuaiShouService service, KuaiShouRoom room) {
        this.service = service;
        this.room = room;
        this.statsService = new KuaiShouPlaywrightStatsService(service, room);
    }

    public void startSubtitle() {
        startSubtitle(false);
    }

    /**
     * 在线人数不依赖“弹幕开关”：房间开播后就要启动 Playwright + WebSocket 统计，
     * 弹幕是否记录由 startSubtitle 单独判断。
     */
    public void startStats() {
        if (room.isLiving() && StrUtil.isNotBlank(room.getLiveStreamId())) {
            statsService.start();
        }
    }

    /**
     * @param force true 表示手动开启，忽略全局 record.openSubtitle 开关（不改配置，仅在本次直播内生效）
     */
    public synchronized void startSubtitle(boolean force) {
        if (!room.isLiving()) {
            log.debug("快手直播间未开播，跳过弹幕记录：{}", room.getNickname());
            return;
        }
        if (StrUtil.isNotBlank(room.getLiveStreamId())) {
            // 在线人数和弹幕开关/风控冷却无关，先独立拉起
            statsService.start();
        }
        if (running) {
            return;
        }
        if (!force && (room.getSetting() == null || !room.getSetting().isOpenSubtitle())) {
            return;
        }
        if (KuaiShouService.isFrequentCooldown() || KuaiShouService.isRecallCooldown()) {
            // 原来这里直接 return，导致本轮直播再也不会重试启动弹幕；
            // 现在按冷却剩余时间排一个补启动任务。
            log.warn("快手请求频繁冷却中，{} 秒后重试启动弹幕：{}",
                    TimeUnit.MILLISECONDS.toSeconds(Math.max(3000L, KuaiShouService.getCooldownRemainMs())), room.getNickname());
            pendingStart = true;
            retryStartLater(force);
            return;
        }
        if (StrUtil.isBlank(room.getLiveStreamId())) {
            log.warn("快手直播间缺少 liveStreamId，无法启动弹幕轮询，稍后重试：{}", room.getNickname());
            pendingStart = true;
            retryStartLater(force);
            return;
        }
        if (room.getStartTime() == null) {
            room.setStartTime(new Date());
        }
        prepareLogs();
        if (subtitleLog == null || chatLog == null) {
            log.error("快手弹幕日志未创建成功，取消本次弹幕监听：{}", room.getNickname());
            return;
        }
        generation++;
        firstBatch = true;
        cursorStreamId = null;
        cursorMap = new JSONObject().set("1", 0).set("2", 0);
        clearSeen();
        messageCount = 0;
        reconnectCount = 0;
        pendingStart = false;
        running = true;
        expected = true;
        startedAtMs = System.currentTimeMillis();
        lastActiveMs = 0L;
        Thread thread = new Thread(this::pollLoop, "kuaishou-recall-" + room.getId());
        thread.setDaemon(true);
        pollThread = thread;
        thread.start();
        write(subtitleLog, room.getRoomKey() + "-" + room.getNickname() + " 直播弹幕轮询已启动（recall）");
        log.info("开启快手弹幕日志记录（recall 轮询）：{}", room.getNickname());
    }

    private void pollLoop() {
        final int gen = generation;
        while (running && generation == gen && !Thread.currentThread().isInterrupted()) {
            try {
                if (KuaiShouService.isFrequentCooldown() || KuaiShouService.isRecallCooldown()) {
                    if (!sleep(5000L)) {
                        break;
                    }
                    continue;
                }
                String streamId = room.getLiveStreamId();
                if (StrUtil.isBlank(streamId)) {
                    if (!sleep(POLL_INTERVAL_MS)) {
                        break;
                    }
                    continue;
                }
                if (!streamId.equals(cursorStreamId)) {
                    // 断流重开/切换直播流后旧游标不再有效，重置后重新建立历史基线
                    cursorStreamId = streamId;
                    cursorMap = new JSONObject().set("1", 0).set("2", 0);
                    clearSeen();
                    firstBatch = true;
                    log.info("快手直播流已变化（{}），重置弹幕游标：{}", streamId, room.getNickname());
                }
                JSONObject data = service.recall(cursorMap);
                if (data != null) {
                    if (generation != gen || !running) {
                        break;
                    }
                    // 只要拿到正常响应就算连接健康，静默直播间没有新弹幕也算
                    lastActiveMs = System.currentTimeMillis();
                    JSONObject nextCursor = data.getJSONObject("feedTypeCursorMap");
                    if (nextCursor != null) {
                        cursorMap = nextCursor;
                    }
                    handleFeed(data, gen);
                }
            } catch (Exception e) {
                log.debug("快手弹幕轮询异常，稍后重试：{}", e.getMessage());
            }
            if (!sleep(POLL_INTERVAL_MS)) {
                break;
            }
        }
        if (running && generation == gen) {
            write(subtitleLog, "【连接断开】快手弹幕轮询线程已退出");
        }
    }

    private void handleFeed(JSONObject data, int gen) {
        if (generation != gen) {
            return;
        }
        JSONObject backTraceFeedMap = data.getJSONObject("backTraceFeedMap");
        if (backTraceFeedMap == null) {
            return;
        }
        JSONObject commentFeed = backTraceFeedMap.getJSONObject("1");
        if (commentFeed == null) {
            return;
        }
        JSONArray historyFeedList = commentFeed.getJSONArray("historyFeedList");
        boolean skipHistory = firstBatch;
        firstBatch = false;
        if (historyFeedList == null || historyFeedList.isEmpty()) {
            return;
        }
        for (int i = 0; i < historyFeedList.size(); i++) {
            String base64 = historyFeedList.getStr(i);
            if (StrUtil.isBlank(base64)) {
                continue;
            }
            try {
                byte[] bytes = Base64.getDecoder().decode(base64);
                WebCommentFeed feed = WebCommentFeed.parseFrom(bytes);
                String id = feed.getId();
                String username = feed.getUser() == null ? "" : feed.getUser().getUserName();
                String content = feed.getContent();
                if (StrUtil.isBlank(content)) {
                    continue;
                }
                String dedupeKey = StrUtil.isBlank(id) ? username + "|" + content : id;
                // 首次请求会带回最近 30 条历史弹幕，只用来建立去重基线，不重复写进本次日志
                if (skipHistory) {
                    addSeen(dedupeKey);
                    continue;
                }
                if (addSeen(dedupeKey)) {
                    write(chatLog, username + "：" + content);
                    messageCount++;
                }
            } catch (Exception e) {
                log.debug("快手弹幕 feed 解码失败：{}", e.getMessage());
            }
        }
    }

    /** 有界去重：满了只淘汰最老的一批，保留近期基线，避免整表清空后重复写入旧弹幕 */
    private boolean addSeen(String id) {
        synchronized (seenCommentIds) {
            if (seenCommentIds.size() >= MAX_SEEN_IDS) {
                Iterator<String> iterator = seenCommentIds.iterator();
                int remove = Math.max(1, MAX_SEEN_IDS / 10);
                while (iterator.hasNext() && remove-- > 0) {
                    iterator.next();
                    iterator.remove();
                }
            }
            return seenCommentIds.add(id);
        }
    }

    private void clearSeen() {
        synchronized (seenCommentIds) {
            seenCommentIds.clear();
        }
    }

    private boolean sleep(long millis) {
        if (!running || Thread.currentThread().isInterrupted()) {
            return false;
        }
        return TimeSleepUtil.sleepMillisQuietly(millis);
    }

    /**
     * 本场聊天弹幕日志路径；没开始或已经关闭返回 null（录制侧开录时会快照）
     */
    public java.nio.file.Path getChatLogPath() {
        LogUtil chat = chatLog;
        return chat == null ? null : chat.getLogPath();
    }

    public synchronized void stopSubtitle() {
        running = false;
        expected = false;
        pendingStart = false;
        generation++;
        statsService.stop();
        Thread thread = pollThread;
        pollThread = null;
        if (thread != null) {
            thread.interrupt();
            if (thread != Thread.currentThread()) {
                try {
                    thread.join(2000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        LogUtil chat = chatLog;
        chatLog = null;
        LogUtil subtitle = subtitleLog;
        subtitleLog = null;
        if (chat != null) {
            try {
                Path logPath = chat.getLogPath();
                chat.close();
                if (Files.exists(logPath) && Files.size(logPath) > 0) {
                    new AssGenerator(10, logPath.toString()).generate();
                    log.info("快手弹幕日志已转换为字幕：{}（本场 {} 条弹幕）", logPath, messageCount);
                    if (subtitle != null) {
                        write(subtitle, "本场共记录 " + messageCount + " 条弹幕，已生成 ASS 字幕");
                    }
                }
            } catch (Exception e) {
                log.error("快手弹幕日志转换成字幕文件失败", e);
            }
        }
        if (subtitle != null) {
            subtitle.close();
        }
    }

    public boolean isRunning() {
        return running;
    }

    /**
     * 弹幕连接健康状态：快手是 recall 轮询，只要还能拿到正常响应就算「已连接」。
     * 超过 90 秒没有有效响应时 connected 置 false，让健康检查能发现假死并触发重连。
     */
    public DanmakuHealthSnapshot health() {
        DanmakuHealthSnapshot health = new DanmakuHealthSnapshot();
        long now = System.currentTimeMillis();
        boolean active = running;
        boolean connected = active && lastActiveMs > 0 && now - lastActiveMs <= CONNECT_STALE_MS;
        health.setEnabled(expected || active);
        health.setRunning(active);
        health.setConnected(connected);
        health.setConnectedSinceMs(startedAtMs);
        health.setLastActiveMs(lastActiveMs);
        health.setReconnectCount(reconnectCount);
        health.setState(describe(active, connected, now));
        return health;
    }

    private String describe(boolean active, boolean connected, long now) {
        if (!expected && !active) {
            return "未开启";
        }
        if (!active) {
            return "轮询线程已停止";
        }
        if (lastActiveMs == 0) {
            return "轮询已启动，等待首次响应";
        }
        if (!connected) {
            long silentSec = Math.max(0L, (now - lastActiveMs) / 1000);
            return "轮询无有效响应（已 " + silentSec + " 秒）";
        }
        long silentSec = Math.max(0L, (now - lastActiveMs) / 1000);
        return "轮询正常（最近 " + silentSec + " 秒内有响应）";
    }

    /**
     * 弹幕假死后的自愈：
     * 1. 线程已退出且本场仍需要弹幕 → 重新启动；
     * 2. 线程还在但超过 90 秒没有有效响应 → 换一代线程重建轮询（保留日志与去重基线），
     *    旧线程通过 generation 校验自行退出，不会出现两路同时写日志。
     */
    public synchronized void restartConnection() {
        if (!room.isLiving()) {
            return;
        }
        if (!running) {
            if (expected) {
                log.warn("快手弹幕轮询线程已退出，重新启动：{}", room.getNickname());
                startSubtitle(true);
            }
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastReconnectAt < RECONNECT_MIN_INTERVAL_MS) {
            log.debug("快手弹幕刚重连过，忽略本次健康检查重连：{}", room.getNickname());
            return;
        }
        long lastAlive = lastActiveMs > 0 ? lastActiveMs : startedAtMs;
        if (now - lastAlive < CONNECT_STALE_MS) {
            log.debug("快手弹幕轮询仍有响应，无需重建：{}", room.getNickname());
            return;
        }
        generation++;
        Thread old = pollThread;
        pollThread = null;
        if (old != null) {
            old.interrupt();
            if (old != Thread.currentThread()) {
                try {
                    old.join(1000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        startedAtMs = now;
        lastActiveMs = 0L;
        lastReconnectAt = now;
        reconnectCount++;
        Thread thread = new Thread(this::pollLoop, "kuaishou-recall-" + room.getId() + "-r" + reconnectCount);
        thread.setDaemon(true);
        pollThread = thread;
        thread.start();
        write(subtitleLog, "【自动重连】轮询超过 " + TimeUnit.MILLISECONDS.toSeconds(CONNECT_STALE_MS)
                + " 秒无响应，已重建轮询线程（第 " + reconnectCount + " 次）");
        log.warn("快手弹幕轮询疑似假死，已重建线程（第 {} 次）：{}", reconnectCount, room.getNickname());
    }

    /**
     * 启动失败（风控冷却 / 还没有 liveStreamId）时延迟补启动，
     * 避免 onChange 只调用一次 startSubtitle 导致整场直播都没有弹幕。
     */
    private void retryStartLater(boolean force) {
        if (!startRetryScheduled.compareAndSet(false, true)) {
            return;
        }
        long cooldown = KuaiShouService.getCooldownRemainMs();
        long delay = Math.min(60_000L, Math.max(5000L, cooldown + 2000L));
        Thread retry = new Thread(() -> {
            if (!TimeSleepUtil.sleepMillisQuietly(delay)) {
                startRetryScheduled.set(false);
                return;
            }
            // 先释放标记再尝试启动：如果这次仍在冷却，会重新排下一次补启动
            startRetryScheduled.set(false);
            if (room.isLiving() && pendingStart) {
                startSubtitle(force);
            }
        }, "kuaishou-subtitle-retry-" + room.getId());
        retry.setDaemon(true);
        retry.start();
        log.info("快手弹幕将在 {} 秒后重试启动：{}", TimeUnit.MILLISECONDS.toSeconds(delay), room.getNickname());
    }

    private void prepareLogs() {
        if (subtitleLog != null && chatLog != null) {
            return;
        }
        String timePrefix = TimeUtil.toTime(new Date(), "yyyy-MM-dd HH-mm-ss");
        try {
            if (subtitleLog == null) {
                subtitleLog = new LogUtil(room, timePrefix + "弹幕日志.log");
            }
            if (chatLog == null) {
                chatLog = new LogUtil(room, timePrefix + "聊天弹幕.log");
            }
        } catch (IOException e) {
            log.error("快手弹幕日志生成失败！", e);
        }
    }

    private void write(LogUtil logUtil, String text) {
        if (logUtil == null || text == null || text.isEmpty()) {
            return;
        }
        try {
            logUtil.highLog(TimeUtil.getNowTime() + " - " + text);
        } catch (Exception e) {
            log.debug("写快手弹幕日志失败：{}", e.getMessage());
        }
    }
}