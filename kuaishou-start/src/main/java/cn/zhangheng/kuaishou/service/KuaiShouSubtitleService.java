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
import java.util.HashSet;
import java.util.Set;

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
    private static final int MAX_SEEN_IDS = 3000;

    private final KuaiShouService service;
    private final KuaiShouRoom room;
    private final KuaiShouPlaywrightStatsService statsService;
    private volatile Thread pollThread;
    private volatile boolean running;
    private LogUtil subtitleLog;
    private LogUtil chatLog;
    private JSONObject cursorMap = new JSONObject().set("1", 0).set("2", 0);
    private final Set<String> seenCommentIds = new HashSet<>();
    private boolean firstBatch = true;
    /** 本场次是否应保持弹幕轮询：startSubtitle 成功后置真，stopSubtitle 后置假，供健康检查判断 */
    private volatile boolean expected;
    /** 本轮轮询的启动时间，0 表示还没启动过 */
    private volatile long startedAtMs;
    /** 最近一次成功拿到轮询响应的时间，0 表示还没成功过 */
    private volatile long lastActiveMs;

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
            log.warn("快手请求频繁冷却中，暂不启动弹幕轮询：{}", room.getNickname());
            return;
        }
        if (StrUtil.isBlank(room.getLiveStreamId())) {
            log.warn("快手直播间缺少 liveStreamId，无法启动弹幕轮询：{}", room.getNickname());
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
        firstBatch = true;
        cursorMap = new JSONObject().set("1", 0).set("2", 0);
        seenCommentIds.clear();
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
        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                if (KuaiShouService.isFrequentCooldown() || KuaiShouService.isRecallCooldown()) {
                    if (!sleep(5000L)) {
                        break;
                    }
                    continue;
                }
                JSONObject data = service.recall(cursorMap);
                if (data != null) {
                    // 只要拿到正常响应就算连接健康，静默直播间没有新弹幕也算
                    lastActiveMs = System.currentTimeMillis();
                    JSONObject nextCursor = data.getJSONObject("feedTypeCursorMap");
                    if (nextCursor != null) {
                        cursorMap = nextCursor;
                    }
                    handleFeed(data);
                }
            } catch (Exception e) {
                log.debug("快手弹幕轮询异常，稍后重试：{}", e.getMessage());
            }
            if (!sleep(POLL_INTERVAL_MS)) {
                break;
            }
        }
        if (running) {
            write(subtitleLog, "【连接断开】快手弹幕轮询线程已退出");
        }
    }

    private void handleFeed(JSONObject data) {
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
                }
            } catch (Exception e) {
                log.debug("快手弹幕 feed 解码失败：{}", e.getMessage());
            }
        }
    }

    private boolean addSeen(String id) {
        if (seenCommentIds.size() > MAX_SEEN_IDS) {
            seenCommentIds.clear();
        }
        return seenCommentIds.add(id);
    }

    private boolean sleep(long millis) {
        if (!running || Thread.currentThread().isInterrupted()) {
            return false;
        }
        return TimeSleepUtil.sleepMillisQuietly(millis);
    }

    public synchronized void stopSubtitle() {
        running = false;
        expected = false;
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
                    log.info("快手弹幕日志已转换为字幕：{}", logPath);
                }
            } catch (IOException e) {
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
     * 弹幕连接健康状态：快手是 recall 轮询，只要还能拿到正常响应就算「已连接」
     */
    public DanmakuHealthSnapshot health() {
        DanmakuHealthSnapshot health = new DanmakuHealthSnapshot();
        boolean active = running;
        boolean connected = active && lastActiveMs > 0;
        health.setEnabled(expected || active);
        health.setRunning(active);
        health.setConnected(connected);
        health.setConnectedSinceMs(startedAtMs);
        health.setLastActiveMs(lastActiveMs);
        health.setState(describe(active, connected));
        return health;
    }

    private String describe(boolean active, boolean connected) {
        if (!expected && !active) {
            return "未开启";
        }
        if (!active) {
            return "轮询线程已停止";
        }
        if (!connected) {
            return "轮询已启动，等待首次响应";
        }
        long silentSec = Math.max(0L, (System.currentTimeMillis() - lastActiveMs) / 1000);
        return "轮询正常（最近 " + silentSec + " 秒内有响应）";
    }

    /**
     * 弹幕假死后的自愈：轮询线程已退出且本场仍需要弹幕时重新拉起，
     * 线程还在跑就不用重建（recall 本身每 3 秒重试，重建没有意义）。
     */
    public void restartConnection() {
        if (!running && expected && room.isLiving()) {
            startSubtitle(true);
            return;
        }
        log.info("快手弹幕为轮询模式，健康检查不重建连接：{}", room.getNickname());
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
