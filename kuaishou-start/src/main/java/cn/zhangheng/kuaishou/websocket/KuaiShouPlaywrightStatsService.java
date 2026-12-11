package cn.zhangheng.kuaishou.websocket;

import cn.hutool.core.util.StrUtil;
import cn.zhangheng.browser.cookie.CookieJar;
import cn.zhangheng.browser.cookie.CookiePlatform;
import cn.zhangheng.browser.factory.MyBrowser;
import cn.zhangheng.browser.factory.PlaywrightBrowserFactory;
import cn.zhangheng.common.util.TimeSleepUtil;
import cn.zhangheng.kuaishou.bean.KuaiShouRoom;
import cn.zhangheng.kuaishou.service.KuaiShouService;
import cn.zhangheng.kuaishou.util.KuaiShouCountUtil;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.WaitUntilState;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import tech.ordinaryroad.live.chat.client.codec.kuaishou.api.KuaishouApis;
import tech.ordinaryroad.live.chat.client.codec.kuaishou.msg.KuaishouDanmuMsg;
import tech.ordinaryroad.live.chat.client.codec.kuaishou.msg.KuaishouGiftMsg;
import tech.ordinaryroad.live.chat.client.codec.kuaishou.msg.KuaishouLikeMsg;
import tech.ordinaryroad.live.chat.client.codec.kuaishou.msg.KuaishouRoomStatsMsg;
import tech.ordinaryroad.live.chat.client.kuaishou.config.KuaishouLiveChatClientConfig;
import tech.ordinaryroad.live.chat.client.kuaishou.listener.IKuaishouMsgListener;
import tech.ordinaryroad.live.chat.client.kuaishou.netty.handler.KuaishouBinaryFrameHandler;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 快手实时在线人数：Playwright 页面拿 websocketInfo，再直连 WebSocket。
 *
 * <p>快手游客直连 {@code /live_api/liveroom/websocketinfo} 会返回 result=400002（滑块验证），
 * 因此这里先用项目已有的 Playwright 浏览器打开真实直播间页面，让页面自己的请求包装器生成
 * {@code __NS_hxfalcon} 签名并请求 websocketinfo；随后从页面初始状态里取 token/websocketUrls，
 * 再交给 {@link KuaiShouDirectWebSocketClient} 建 WebSocket，读取
 * {@code SCWebFeedPush.displayWatchingCount} / {@code SCWebLiveWatchingUsers.displayWatchingCount}。</p>
 *
 * <p>弹幕仍然走 recall 轮询，本类只负责在线人数，不重复消费弹幕。</p>
 */
@Slf4j
public class KuaiShouPlaywrightStatsService {
    private static final long WS_INFO_REFRESH_MS = TimeUnit.MINUTES.toMillis(4);
    private static final long WS_INFO_FAIL_RETRY_MS = TimeUnit.MINUTES.toMillis(2);
    private static final long PAGE_LOAD_TIMEOUT_MS = 30_000L;
    private static final long PAGE_STATE_WAIT_MS = 12_000L;

    private final KuaiShouService service;
    private final KuaiShouRoom room;
    private volatile boolean running;
    private volatile Thread thread;
    private volatile KuaiShouDirectWebSocketClient client;
    /** 最近一次收到在线人数推送的时间：用来判断 WebSocket 是否还活着，决定要不要刷新 token */
    private volatile long lastOnlineAt = 0L;
    /** 游客模式被快手隐藏在线人数时只提示一次，避免每个房间每轮都打日志 */
    private static volatile boolean shieldWarned = false;
    /** 连续命中 needShieldWatchingCount 的次数：页面偶发没取到 token 时不能一次就永久放弃 */
    private int shieldStrikes = 0;

    public KuaiShouPlaywrightStatsService(KuaiShouService service, KuaiShouRoom room) {
        this.service = service;
        this.room = room;
    }

    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        Thread t = new Thread(this::loop, "kuaishou-ws-stats-" + room.getId());
        t.setDaemon(true);
        thread = t;
        t.start();
        log.info("启动快手实时在线人数（Playwright + WebSocket）：{}", room.getNickname());
    }

    public synchronized void stop() {
        running = false;
        Thread t = thread;
        thread = null;
        if (t != null) {
            t.interrupt();
            if (t != Thread.currentThread()) {
                try {
                    t.join(3000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        closeClient();
    }

    public boolean isRunning() {
        return running;
    }

    private void loop() {
        while (running && !Thread.currentThread().isInterrupted()) {
            if (!room.isLiving()) {
                // 下播后不再反复开页面，等 stopSubtitle 收尾
                if (!sleep(10_000L)) {
                    break;
                }
                continue;
            }
            WsInfo info = null;
            try {
                info = fetchWsInfo();
            } catch (Throwable e) {
                log.debug("快手 Playwright 获取 websocketInfo 失败：{}", e.getMessage());
            }
            if (info == null || StrUtil.isBlank(info.getToken()) || info.getUrls().isEmpty()) {
                if (info != null && info.isNeedShieldWatchingCount() && StrUtil.isBlank(room.getCookie())) {
                    // 快手游客页面明确开启 needShieldWatchingCount 时，无论怎么刷新都不会给人数，
                    // 继续每 2 分钟开一次页面只是白白消耗浏览器资源。
                    // 但页面偶发没取到 token 也会走到这里，连续 3 次才认定为游客态硬限制。
                    shieldStrikes++;
                    if (shieldStrikes >= 3) {
                        if (!shieldWarned) {
                            shieldWarned = true;
                            log.info("快手游客态隐藏在线人数（needShieldWatchingCount=1），停止在线统计；配置 Cookie.KuaiShou 后重新进入直播间可统计");
                        }
                        break;
                    }
                } else {
                    shieldStrikes = 0;
                }
                log.warn("快手页面未拿到 websocketInfo（可能仍被反爬拦截），{} 秒后重试：{}",
                        TimeUnit.MILLISECONDS.toSeconds(WS_INFO_FAIL_RETRY_MS), room.getNickname());
                if (!sleep(WS_INFO_FAIL_RETRY_MS)) {
                    break;
                }
                continue;
            }
            shieldStrikes = 0;
            try {
                connect(info);
                lastOnlineAt = System.currentTimeMillis();
                // WebSocket 一直有推送就保持长连接，不再固定 4 分钟重建；
                // 只有连续 4 分钟没有任何在线人数消息，才重新开页面刷新 token。
                while (running && !Thread.currentThread().isInterrupted()) {
                    if (!sleep(30_000L)) {
                        break;
                    }
                    if (System.currentTimeMillis() - lastOnlineAt < WS_INFO_REFRESH_MS) {
                        continue;
                    }
                    log.info("快手在线人数 {} 秒未更新，刷新 websocketInfo：{}",
                            TimeUnit.MILLISECONDS.toSeconds(WS_INFO_REFRESH_MS), room.getNickname());
                    break;
                }
            } catch (Throwable e) {
                log.warn("快手 WebSocket 连接失败：{}", e.getMessage());
                if (!sleep(30_000L)) {
                    break;
                }
            } finally {
                closeClient();
            }
        }
    }

    private WsInfo fetchWsInfo() {
        MyBrowser myBrowser = PlaywrightBrowserFactory.getBrowser(
                "kuaishou-ws-" + room.getRoomKey(), 180_000L, false);
        Page page = null;
        try {
            page = myBrowser.newPage(null);
            String cookie = service.getCookieHeader();
            if (StrUtil.isNotBlank(cookie)) {
                // 直播间地址可能是 live.kuaishou.cn，Cookie 只设 .kuaishou.com 时页面根本带不上登录态
                // 与主 Cookie 池一致时走池（fromJar=true），页面轮换出的新值才会回写
                boolean fromJar = cookie.equals(CookieJar.get(CookiePlatform.KuaiShou));
                CookieJar.applyTo(myBrowser.getContent(), CookiePlatform.KuaiShou, fromJar ? null : cookie);
                myBrowser.getContent().setCookie(".kuaishou.cn", cookie);
            }
            page.navigate(room.getRoomUrl(), new Page.NavigateOptions()
                    .setWaitUntil(WaitUntilState.DOMCONTENTLOADED)
                    .setTimeout(PAGE_LOAD_TIMEOUT_MS));
            long deadline = System.currentTimeMillis() + PAGE_STATE_WAIT_MS;
            WsInfo last = null;
            while (running && System.currentTimeMillis() < deadline) {
                Object result = page.evaluate(SCRIPT);
                WsInfo info = toWsInfo(result);
                if (info != null) {
                    last = info;
                    if (!info.getUrls().isEmpty() && StrUtil.isNotBlank(info.getToken())) {
                        return info;
                    }
                    if (info.isForbidden()) {
                        log.debug("快手 websocketInfo 被拦截，forbiddenState={}，liveStreamId={}",
                                info.getForbiddenState(), info.getLiveStreamId());
                        return info;
                    }
                }
                page.waitForTimeout(800);
            }
            return last;
        } catch (Throwable e) {
            log.debug("Playwright 读取快手页面状态异常：{}", e.getMessage());
            return null;
        } finally {
            // 页面轮换出的 Cookie 收回平台主 Cookie 池，其它快手直播间直接复用
            PlaywrightBrowserFactory.syncCookie("kuaishou-ws-" + room.getRoomKey());
            if (page != null) {
                myBrowser.closePage(page);
            }
        }
    }

    private static final String SCRIPT = "() => {\n" +
            "  try {\n" +
            "    const s = window.__INITIAL_STATE__ || {};\n" +
            "    const lr = s.liveroom || {};\n" +
            "    const list = lr.playList || [];\n" +
            "    const p = list[0] || {};\n" +
            "    const wi = p.websocketInfo || {};\n" +
            "    const urls = wi.websocketUrls || lr.websocketUrls || [];\n" +
            "    const token = wi.token || lr.token || '';\n" +
            "    const liveStreamId = wi.liveStreamId || (p.liveStream && p.liveStream.id) || '';\n" +
            "    const watch = (p.config && p.config.watchingCount) || '';\n" +
            "    const forbidden = (p.status && p.status.forbiddenState) || 0;\n" +
            // 快手页面 config 用的是扁平 key（pcLive.webConfig.needShieldWatchingCount），不是嵌套对象
            "    const cfg = (s.pcConfig && s.pcConfig.pcConfig && s.pcConfig.pcConfig.config) || {};\n" +
            "    const shield = cfg['pcLive.webConfig.needShieldWatchingCount'] || 0;\n" +
            "    return { token: token, urls: urls, liveStreamId: liveStreamId, watchingCount: watch, forbiddenState: forbidden," +
            "       needShieldWatchingCount: shield };\n" +
            "  } catch (e) { return { error: String(e) }; }\n" +
            "}";

    @SuppressWarnings("unchecked")
    private WsInfo toWsInfo(Object result) {
        if (!(result instanceof Map)) {
            return null;
        }
        Map<String, Object> map = (Map<String, Object>) result;
        if (map.get("error") != null) {
            return null;
        }
        WsInfo info = new WsInfo();
        info.setToken(asString(map.get("token")));
        info.setLiveStreamId(asString(map.get("liveStreamId")));
        info.setWatchingCount(asString(map.get("watchingCount")));
        Object forbidden = map.get("forbiddenState");
        info.setForbidden(forbidden instanceof Number && ((Number) forbidden).intValue() != 0);
        info.setForbiddenState(forbidden instanceof Number ? ((Number) forbidden).intValue() : 0);
        Object needShield = map.get("needShieldWatchingCount");
        info.setNeedShieldWatchingCount(needShield instanceof Number && ((Number) needShield).intValue() != 0);
        Object urls = map.get("urls");
        List<String> websocketUrls = new ArrayList<>();
        if (urls instanceof List) {
            for (Object u : (List<?>) urls) {
                if (u != null && StrUtil.isNotBlank(String.valueOf(u))) {
                    websocketUrls.add(String.valueOf(u));
                }
            }
        }
        info.setUrls(websocketUrls);
        if (StrUtil.isNotBlank(info.getWatchingCount())) {
            // 某些页面版本即使 websocketinfo 失败，也会在 config 里带当前房间在线人数
            updateOnline(info.getWatchingCount());
        }
        return info;
    }

    private String asString(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private void connect(WsInfo info) {
        String url = info.getUrls().get(0);
        KuaishouApis.RoomInitResult initResult = new KuaishouApis.RoomInitResult();
        initResult.setToken(info.getToken());
        initResult.setLiveStreamId(StrUtil.isNotBlank(info.getLiveStreamId()) ? info.getLiveStreamId() : room.getLiveStreamId());
        initResult.setWebsocketUrls(info.getUrls());
        KuaishouLiveChatClientConfig config = KuaishouLiveChatClientConfig.builder()
                .roomId(room.getId())
                .websocketUri(url)
                .cookie(service.getCookieHeader())
                .autoReconnect(false)
                .build();
        KuaiShouDirectWebSocketClient wsClient = new KuaiShouDirectWebSocketClient(
                config, initResult, service.getCookieHeader(), new StatsListener());
        client = wsClient;
        wsClient.connect();
        log.info("快手 WebSocket 已连接：{} -> {}", room.getNickname(), url);
    }

    private void closeClient() {
        KuaiShouDirectWebSocketClient c = client;
        client = null;
        if (c != null) {
            try {
                c.disconnect(true);
            } catch (Throwable ignore) {
            }
            try {
                c.destroy();
            } catch (Throwable ignore) {
            }
        }
    }

    private void updateOnline(String displayCount) {
        Integer count = KuaiShouCountUtil.parse(displayCount);
        if (count == null) {
            return;
        }
        lastOnlineAt = System.currentTimeMillis();
        room.setUserCountStr(displayCount);
        room.setOnlineCount(count);
        Integer max = room.getMaxOnlineCount();
        if (max == null || count > max) {
            room.setMaxOnlineCount(count);
        }
        log.debug("快手在线人数更新：{} = {}（{}）", room.getNickname(), displayCount, count);
    }

    private boolean sleep(long millis) {
        if (!running || Thread.currentThread().isInterrupted()) {
            return false;
        }
        return TimeSleepUtil.sleepMillisQuietly(millis);
    }

    private class StatsListener implements IKuaishouMsgListener {
        @Override
        public void onRoomStatsMsg(KuaishouBinaryFrameHandler handler, KuaishouRoomStatsMsg msg) {
            if (msg == null) {
                return;
            }
            updateOnline(msg.getWatchingCount());
        }

        @Override
        public void onDanmuMsg(KuaishouBinaryFrameHandler handler, KuaishouDanmuMsg msg) {
            // 弹幕走 recall 轮询，WebSocket 只取在线人数
        }

        @Override
        public void onGiftMsg(KuaishouBinaryFrameHandler handler, KuaishouGiftMsg msg) {
        }

        @Override
        public void onLikeMsg(KuaishouBinaryFrameHandler handler, KuaishouLikeMsg msg) {
        }
    }

    @Data
    public static class WsInfo {
        private String token;
        private String liveStreamId;
        private List<String> urls = new ArrayList<>();
        private String watchingCount;
        private boolean forbidden;
        private int forbiddenState;
        private boolean needShieldWatchingCount;
    }
}
