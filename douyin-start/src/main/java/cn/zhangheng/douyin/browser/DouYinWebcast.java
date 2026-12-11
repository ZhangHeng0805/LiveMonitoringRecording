package cn.zhangheng.douyin.browser;

import cn.hutool.core.util.StrUtil;
import cn.zhangheng.browser.exception.PlaywrightErrorInfo;
import cn.zhangheng.browser.exception.PlaywrightExceptionParser;
import cn.zhangheng.browser.factory.MyBrowser;
import cn.zhangheng.browser.factory.PlaywrightBrowserFactory;
import cn.zhangheng.browser.util.BrowserUtil;
import cn.zhangheng.common.setting.ConfigKit;
import cn.zhangheng.record.bean.Room;
import cn.zhangheng.record.bean.RoomSetting;
import cn.zhangheng.record.bean.Setting;
import cn.zhangheng.record.util.LogUtil;
import cn.zhangheng.douyin.bean.DouYinRoomCounter;
import cn.zhangheng.douyin.bean.DouYinRoom;
import cn.zhangheng.record.*;
import com.microsoft.playwright.*;
import com.microsoft.playwright.options.WaitUntilState;
import com.zhangheng.util.TimeUtil;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.util.Scanner;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static cn.zhangheng.douyin.browser.DouYinBrowserUtil.*;


/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/05/10 星期日 04:48
 * @version: 1.0
 * @description: 抖音直播弹幕
 */
@Slf4j
public class DouYinWebcast {
    public static final String TARGET_WSS = ".douyin.com/webcast/im/push/v2/";
    private final DouYinRoom room;
    @Getter
    private volatile boolean isRunning = false;
    private Thread webcastThread;
    private MessageListener messageListener;
    private SocketListener socketListener;
    private DouYinWebSocket socket;
    /** 连接代次：健康检查重连时用来区分新旧弹幕线程，避免旧线程退出清掉新线程状态 */
    private final AtomicInteger generation = new AtomicInteger();
    /** 本房间用哪个账号连弹幕（单账号独占闸门的 key） */
    private volatile String sessionOwner;
    /** 是否在排队等其它直播间让出同账号的弹幕会话 */
    @Getter
    private volatile boolean waitingSession = false;


    public DouYinWebcast(DouYinRoom room) {
        this.room = room;
    }

    public static void main(String[] args) throws IOException {

        System.out.println("===== 抖音直播弹幕获取 =====");
        Scanner scanner = new Scanner(System.in);
        System.out.print("请输入抖音直播间ID: ");
        String id = scanner.nextLine();
        if (StrUtil.isBlank(id)) {
            System.out.println("直播间ID不能为空！");
            return;
        }
        System.out.print("请输入抖音cookie(选填): ");
        String cookie = scanner.nextLine();
        Setting setting = ConfigKit.get(Setting.class);
        if (StrUtil.isNotBlank(cookie)) {
            setting.setCookieDouYin(cookie);
        }
        DouYinRoom room = new DouYinRoom(id);
        room.setSetting(RoomSetting.from(setting, Room.Platform.DouYin));
        room.setCounter(new DouYinRoomCounter());
        DouYinWebcast webcast = new DouYinWebcast(room);
        webcast.setSocketListener(new SocketListener() {
            @Override
            public void onOpen(okhttp3.WebSocket ws, okhttp3.Response response) {
                try {
                    String fileName = TimeUtil.toTime(room.getStartTime(), "yyyy-MM-dd HH-mm-ss") + "直播弹幕.log";
                    LogUtil logUtil = new LogUtil(room, fileName);
                    webcast.setMessageListener(getDouYinWebSocketMessageListener(room, webcast, logUtil));
                } catch (IOException e) {
                    e.printStackTrace();
                }
            }
        });
        webcast.start();
    }

    private static MessageListener getDouYinWebSocketMessageListener(DouYinRoom room, DouYinWebcast webcast, LogUtil logUtil) throws IOException {

        return new MessageListener() {
            @Override
            public void chat(String info, DouyinMessageOuter.ChatMessage msg) {
                String x = "【聊天】" + info;
                System.out.println(x);
                logUtil.highLog(x);
            }

            @Override
            public void gift(String info, DouyinMessageOuter.GiftMessage msg) {
                String x = "【礼物】" + info;
                System.out.println(x);
                logUtil.highLog(x);
                room.getCounter().setTotalGift(info);
            }

            @Override
            public void stats(String info, DouyinMessageOuter.RoomUserSeqMessage msg) {
                String x = "【统计】" + info;
                System.out.println(x);
                logUtil.highLog(x);
            }

            @Override
            public void online(String info, DouyinMessageOuter.RoomStatsMessage msg) {
                String x = "【在线】" + info;
                System.out.println(x);
                logUtil.highLog(x);
                room.getCounter().setMaxOnlineUsers(msg.getTotal());
            }

            @Override
            public void roomRank(String info, DouyinMessageOuter.RoomRankMessage msg) {
                String x = "【排名】" + info;
                System.out.println(x);
                logUtil.highLog(x);
            }

            @Override
            public void member(String info, DouyinMessageOuter.MemberMessage msg) {
                String x = "【进场】" + info;
                System.out.println(x);
                logUtil.highLog(x);
            }

            @Override
            public void like(String info, DouyinMessageOuter.LikeMessage msg) {
                String x = "【点赞】" + info;
                System.out.println(x);
                logUtil.highLog(x);
            }

            @Override
            public void social(String info, DouyinMessageOuter.SocialMessage msg) {
                String x = "【关注】" + info;
                System.out.println(x);
                logUtil.highLog(x);
            }

            @Override
            public void control(String info, DouyinMessageOuter.ControlMessage msg) {
                String x = "【状态】" + info;
                x += room.getCounter().toString();
                logUtil.highLog(x);
                if (msg.getStatus() == 3) {
                    webcast.stop();
                    logUtil.close();
                }
                System.out.println(x);
            }
        };
    }

    public void start() {
        // 每次 start 换一代：旧线程退出时不能把新线程的运行标记清掉（健康检查重连会用到）
        final int generation = this.generation.incrementAndGet();
        isRunning = true;
        this.webcastThread = new Thread(() -> {
            // 抖音同一账号同时只能在一个直播间有弹幕连接，先抢会话，抢不到就排队等
            String owner = DouYinWsSession.ownerOf(room);
            sessionOwner = owner;
            try {
                if (!awaitSession(owner, generation)) {
                    return;
                }
                WebSocketModel wss = getWss(room);
                if (room.isLiving()) {
                    int tryCount = 0;
                    while (isRunning && !wss.isUse() && tryCount++ < 5) {
                        log.debug("获取直播弹幕wss重试{}次。。。", tryCount);
                        wss = getWss(room);
                    }
                    if (wss.isUse()) {
                        room.setSubtitleRunning(true);
                        socket = new DouYinWebSocket();
                        socket.setMessageListener(messageListener);
                        socket.setSocketListener(socketListener);
                        log.info((room.getNickname() + " 直播间已开启！弹幕连接中。。。"));
                        socket.connect(wss);
                    } else {
                        log.warn("获取直播弹幕wss重试{}次,仍然获取失败！", tryCount);
                    }
                }
            } finally {
                // 只有「当前这一代」才交还会话：重连时旧线程晚退出，不能把新线程刚拿到的会话放掉
                if (this.generation.get() == generation) {
                    DouYinWsSession.release(owner, room.getRoomKey());
                    waitingSession = false;
                    room.setSubtitleRunning(false);
                    isRunning = false;
                }
                log.debug("直播弹幕结束！");
            }
        });
        webcastThread.setName(room.getNickname() + "[" + room.getId() + "]" + "弹幕监听");
        webcastThread.start();
    }

    /**
     * 抢同账号的弹幕会话：抢不到就每 10 秒重试一次，持有者下播/断开会立刻让出。
     * 排队期间直播状态刷新与录制完全不受影响，只是没有弹幕。
     *
     * @return true 表示拿到会话，可以继续连；false 表示被 stop 打断
     */
    private boolean awaitSession(String owner, int generation) {
        while (isRunning && this.generation.get() == generation) {
            if (DouYinWsSession.tryAcquire(owner, room.getRoomKey())) {
                if (waitingSession) {
                    log.info("同账号的弹幕会话已轮到本直播间[{}]，开始连接", room.getId());
                }
                waitingSession = false;
                return true;
            }
            if (!waitingSession) {
                waitingSession = true;
                log.warn("同账号已在直播间[{}]建立弹幕连接，本直播间[{}]弹幕排队等待（抖音限制单账号同时只能进一个直播间，录制与在线人数不受影响）",
                        DouYinWsSession.holder(owner), room.getId());
            }
            try {
                Thread.sleep(10_000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        waitingSession = false;
        return false;
    }

    public void setMessageListener(MessageListener messageListener) {
        this.messageListener = messageListener;
        if (socket != null) socket.setMessageListener(messageListener);
    }

    public void setSocketListener(SocketListener socketListener) {
        this.socketListener = socketListener;
        if (socket != null) socket.setSocketListener(socketListener);
    }

    public void stop() {
        stopInternal(true);
    }

    /**
     * @param releaseSession 是否交还同账号的弹幕会话。重连时要传 false：
     *                       会话还是本房间的，交还出去会被排队中的其它直播间抢走
     */
    private void stopInternal(boolean releaseSession) {
        // 作废当前这一代，旧线程退出时不再改动运行标记
        generation.incrementAndGet();
        isRunning = false;
        room.setSubtitleRunning(false);
        DouYinWebSocket s = socket;
        if (s != null) {
            s.close();
        }
        Thread thread = webcastThread;
        webcastThread = null;
        if (thread != null) {
            thread.interrupt();
        }
        if (releaseSession) {
            // 主动让出会话，排队中的直播间不用等租约过期
            DouYinWsSession.release(sessionOwner, room.getRoomKey());
        }
        waitingSession = false;
    }

    /**
     * 弹幕连接是否可用（供健康检查）
     */
    public boolean isConnected() {
        DouYinWebSocket s = socket;
        boolean connected = s != null && s.isConnected();
        if (connected) {
            // 健康检查是准点心跳，顺便给会话续约，证明本房间仍然活着
            DouYinWsSession.renew(sessionOwner, room.getRoomKey());
        }
        return connected;
    }

    public long getConnectedSinceMs() {
        DouYinWebSocket s = socket;
        return s == null ? 0L : s.getConnectedSinceMs();
    }

    public long getLastMessageMs() {
        DouYinWebSocket s = socket;
        if (s != null) {
            DouYinWsSession.renew(sessionOwner, room.getRoomKey());
            return s.getLastMessageMs();
        }
        return 0L;
    }

    /**
     * 连接假死/断线后重建弹幕连接：停掉旧线程与 socket，再按原流程重新抓 wss 并连接。
     * 不销毁弹幕日志，避免一次重连把本场日志切成两段。
     */
    public void forceReconnect() {
        if (!isRunning) {
            return;
        }
        log.warn("抖音弹幕连接疑似假死，重建弹幕连接：{}", room.getNickname());
        // 重连不交还会话：这个账号的弹幕仍然归本房间，交还出去会被排队中的直播间抢走
        stopInternal(false);
        if (room.isLiving()) {
            start();
        }
    }

    public static WebSocketModel getWss(DouYinRoom room) {
        // 数据刷新阶段已经抓过 wss 时直接复用，不再为弹幕线程重新打开一次直播页
        WebSocketModel cached = getCachedWebcastWss(room);
        if (cached != null) {
            log.debug("{} 复用数据页缓存的弹幕 wss，跳过页面加载", room.getId());
            return cached;
        }
        WebSocketModel wss = browserGetWssUrl1(room);
        return wss;
    }

    private static WebSocketModel browserGetWssUrl1(DouYinRoom room) {
        long sta = System.currentTimeMillis();
        String roomUrl = room.getRoomUrl();
        WebSocketModel wss = new WebSocketModel();
        if (roomUrl == null || roomUrl.trim().isEmpty()) {
            log.error("直播间URL为空，无法发起请求");
            return wss;
        }
        MyBrowser myBrowser = PlaywrightBrowserFactory.getBrowser(room.getRoomKey(), room.getSetting().getDelayIntervalSec() * 3000L, false);
        Page page = null;
        AtomicReference<WebSocket> targetWebSocket = new AtomicReference<>();
        CountDownLatch webSocketLatch = new CountDownLatch(1);
        Consumer<WebSocket> webSocketHandler = webSocket -> {
            if (webSocket != null && webSocket.url().contains(TARGET_WSS)
                    && targetWebSocket.compareAndSet(null, webSocket)) {
                webSocketLatch.countDown();
            }
        };
        try {
            page = myBrowser.newPage(null);
            setRoomCookie(room, myBrowser);
            // 先挂 WebSocket 监听，再导航；否则连接通常已经建立，waitForWebSocket 只能等到超时
            page.onWebSocket(webSocketHandler);
            boolean navigated = BrowserUtil.navigatePage(room.getRoomUrl(), page, WaitUntilState.DOMCONTENTLOADED);
            if (!navigated) return wss;

            // 先等 WebSocket，再解析页面状态。能拿到连接本身就说明直播间在开播，
            // 这样正常路径不需要再读一遍整页 content。
            WebSocket webSocket = await(targetWebSocket, webSocketLatch, 6_000);
            if (webSocket == null) {
                boolean success = room.isLiving();
                if (!success) {
                    success = Boolean.TRUE.equals(extractRoomInfo(room, page));
                }
                webSocket = targetWebSocket.get();
                if (webSocket == null && success && room.isLiving()) {
                    log.info("页面未捕获到弹幕 WebSocket，重新监听！");
                    page.reload(new Page.ReloadOptions().setTimeout(8_000).setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                    webSocket = await(targetWebSocket, webSocketLatch, 4_000);
                }
            }
            if (webSocket != null) {
                room.setLiving(true);
                wss.setUserAgent(myBrowser.getContent().getUserAgent());
                wss.setUrl(webSocket.url());
                wss.setCookie(BrowserUtil.toCookieStr(page.context().cookies()));
                cacheWebcastWss(room, myBrowser, page, webSocket);
            } else {
                log.warn("未能捕获弹幕 WebSocket：{}", room.getRoomUrl());
                // 没有 wss 时再确认一次状态，避免弹幕线程对已下播页面继续重试
                extractRoomInfo(room, page);
            }
            navigateAfterHandle(myBrowser);
        } catch (PlaywrightException pe) {
            PlaywrightErrorInfo errorInfo = PlaywrightExceptionParser.parse(pe);
            log.error("获取直播弹幕wss失败！{}", errorInfo.toSimpleString());
        } catch (Exception e) {
            log.error("获取直播弹幕wss失败！{}", e.getMessage());
        } finally {
            if (page != null) {
                try {
                    page.offWebSocket(webSocketHandler);
                } catch (Exception ignored) {
                }
            }
            // 页面导航后被抖音轮换的 ttwid/msToken 收回平台主 Cookie 池，别的直播间才能复用同一份登录态
            PlaywrightBrowserFactory.syncCookie(room.getRoomKey());
            myBrowser.closePage(page);
            log.debug("直播间[{}]获取弹幕 wss 耗时 {}ms", room.getId(), System.currentTimeMillis() - sta);
        }
        return wss;
    }

    private static <T> T await(AtomicReference<T> ref, CountDownLatch latch, long timeoutMs) {
        T value = ref.get();
        if (value != null) {
            return value;
        }
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return ref.get();
    }

//    public static WebSocketModel browserGetWssUrl2(DouYinRoom room) {
//        // 校验房间URL有效性
//        String roomUrl = room.getRoomUrl();
//        if (roomUrl == null || roomUrl.trim().isEmpty()) {
//            log.error("直播间URL为空，无法发起请求");
//            return null;
//        }
//        AtomicReference<String> wss = new AtomicReference<>(null);
//        Page page = null;
//        Consumer<WebSocket> handler = null;
//        boolean headless = true;
//        String userAgent = UserAgentUtil.getRandomPc();
//        if (room.getSetting() != null) {
//            headless = !Objects.equals(room.getSetting().getBrowserHeadless(), Boolean.FALSE);
//        }
//        try (Playwright playwright = Playwright.create();
//             Browser browser = playwright.chromium().launch(BrowserUtil.getLaunchOptions(headless));
//        ) {
//            Browser.NewContextOptions contextOptions = new Browser.NewContextOptions().setUserAgent(userAgent);
//            BrowserContext context = browser.newContext(contextOptions);
//            page = context.newPage();
//            setRoomCookie(room, page);
//            CountDownLatch latch = new CountDownLatch(1);
//
//            handler = ws -> {
//                String url = ws.url();
//                if (url.indexOf(TARGET_WSS) > 0) {
//                    wss.set(url);
//                    latch.countDown();
//                    log.info("成功捕获目标webSocket!");
//                }
//            };
//
//            page.onWebSocket(handler);
//
//            BrowserUtil.navigatePage(room.getRoomUrl(), page, WaitUntilState.LOAD);
//            //提取界面信息
//            extractRoomInfo(room, page);
//            if (room.isLiving()) {
//                try {
//                    latch.await(15, TimeUnit.SECONDS);
//                    if (wss.get() != null) {
//                        WebSocketModel webSocketModel = new WebSocketModel();
//                        webSocketModel.setUserAgent(userAgent);
//                        webSocketModel.setUrl(wss.get());
//                        webSocketModel.setCookie(BrowserUtil.toCookieStr(page.context().cookies()));
//                        return webSocketModel;
//                    }
//                } catch (Exception e) {
//                    log.error("等待捕获webSocket失败！", e);
//                }
//            } else {
//                latch.countDown();
//            }
//            System.out.println("直播间未开启直播！");
//        } catch (Exception e) {
//            log.error("获取直播弹幕wss失败！{}", e.getMessage());
//        } finally {
//            if (handler != null) {
//                page.offWebSocket(handler);
//            }
//
//        }
//        return null;
//    }

}
