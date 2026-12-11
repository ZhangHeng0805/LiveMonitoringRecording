package cn.zhangheng.douyin.browser;

import cn.hutool.core.util.StrUtil;
import cn.zhangheng.browser.exception.PlaywrightErrorInfo;
import cn.zhangheng.browser.exception.PlaywrightExceptionParser;
import cn.zhangheng.browser.cookie.CookiePlatform;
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
    /** 游客态多久尝试一次升级回登录态（账号空闲时） */
    private static final long UPGRADE_RETRY_MS = 60_000L;
    private final DouYinRoom room;
    @Getter
    private volatile boolean isRunning = false;
    private Thread webcastThread;
    private MessageListener messageListener;
    private SocketListener socketListener;
    private DouYinWebSocket socket;
    /** 连接代次：健康检查重连时用来区分新旧弹幕线程，避免旧线程退出清掉新线程状态 */
    private final AtomicInteger generation = new AtomicInteger();
    /** 本次连接用的身份：LOGIN=用户账号，GUEST=游客 */
    @Getter
    private volatile AccountMode accountMode = null;
    private volatile long lastUpgradeAttemptMs = 0L;

    /**
     * 弹幕连接身份：本场抢到账号就是 LOGIN，否则 GUEST。
     * 账号同一时间只租给一个直播间，所以身份不会中途被别人抢走。
     */
    public enum AccountMode {
        LOGIN("用户"), GUEST("游客");
        private final String label;

        AccountMode(String label) {
            this.label = label;
        }

        public String getLabel() {
            return label;
        }
    }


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
            // 账号由开播时的账号池租约决定（一个账号同一时间只属于一个直播间）。
            // 有账号就用账号连弹幕；没有账号就用开播时那份游客 Cookie，身份互不冲突。
            String leased = DouYinAccountPool.leasedCookie(room);
            boolean login = StrUtil.isNotBlank(leased);
            accountMode = login ? AccountMode.LOGIN : AccountMode.GUEST;
            room.setDanmakuAccount(accountMode.name());
            if (login) {
                log.info("直播间[{}]弹幕使用账号[{}]连接", room.getId(), room.getAccountId());
            } else {
                log.info("直播间[{}]本场没有空闲账号，弹幕使用游客 Cookie 连接（无礼物/进场数据）", room.getId());
            }
            try {
                WebSocketModel wss = getWss(room, login);
                if (room.isLiving()) {
                    int tryCount = 0;
                    while (isRunning && !wss.isUse() && tryCount++ < 5) {
                        log.debug("获取直播弹幕wss重试{}次。。。", tryCount);
                        wss = getWss(room, login);
                    }
                    if (wss.isUse()) {
                        room.setSubtitleRunning(true);
                        socket = new DouYinWebSocket();
                        socket.setMessageListener(messageListener);
                        socket.setSocketListener(socketListener);
                        log.info("{} 直播间已开启！弹幕连接中。。。（{}）", room.getNickname(), accountMode.getLabel());
                        socket.connect(wss);
                    } else {
                        log.warn("获取直播弹幕wss重试{}次,仍然获取失败！", tryCount);
                    }
                }
            } finally {
                // 账号租约不在这里释放：一直占到弹幕结束（DouYinSubtitleService.stopSubtitle）为止
                if (this.generation.get() == generation) {
                    room.setSubtitleRunning(false);
                    room.setDanmakuAccount(null);
                    accountMode = null;
                    isRunning = false;
                }
                log.debug("直播弹幕结束！");
            }
        });
        webcastThread.setName(room.getNickname() + "[" + room.getId() + "]" + "弹幕监听");
        webcastThread.start();
    }

    /**
     * 弹幕以游客身份连上后，如果这个房间后来才拿到账号（开播抢账号比开弹幕晚一步），
     * 补一次重连切回账号态，拿回礼物/进场数据。由健康检查周期调用，重连在后台线程做。
     */
    public void tryUpgradeToLogin() {
        if (!isRunning || accountMode != AccountMode.GUEST) {
            return;
        }
        if (StrUtil.isBlank(DouYinAccountPool.leasedCookie(room))) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastUpgradeAttemptMs < UPGRADE_RETRY_MS) {
            return;
        }
        lastUpgradeAttemptMs = now;
        Thread thread = new Thread(() -> {
            log.info("直播间[{}]已拿到账号[{}]，弹幕从游客切换回账号态", room.getId(), room.getAccountId());
            forceReconnect();
        }, room.getNickname() + "-弹幕升级");
        thread.setDaemon(true);
        thread.start();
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
        stopInternal();
    }

    private void stopInternal() {
        // 作废当前这一代，旧线程退出时不再改动运行标记
        generation.incrementAndGet();
        isRunning = false;
        room.setSubtitleRunning(false);
        accountMode = null;
        room.setDanmakuAccount(null);
        DouYinWebSocket s = socket;
        if (s != null) {
            s.close();
        }
        Thread thread = webcastThread;
        webcastThread = null;
        if (thread != null) {
            thread.interrupt();
        }
    }

    /**
     * 弹幕连接是否可用（供健康检查）
     */
    public boolean isConnected() {
        DouYinWebSocket s = socket;
        return s != null && s.isConnected();
    }

    public long getConnectedSinceMs() {
        DouYinWebSocket s = socket;
        return s == null ? 0L : s.getConnectedSinceMs();
    }

    public long getLastMessageMs() {
        DouYinWebSocket s = socket;
        return s == null ? 0L : s.getLastMessageMs();
    }

    /**
     * 连接假死/断线后重建弹幕连接：停掉旧线程与 socket，再按原流程重新抓 wss 并连接。
     * 不销毁弹幕日志，避免一次重连把本场日志切成两段；账号租约始终留在房间上。
     */
    public void forceReconnect() {
        if (!isRunning) {
            return;
        }
        log.warn("抖音弹幕连接疑似假死，重建弹幕连接：{}", room.getNickname());
        stopInternal();
        if (room.isLiving()) {
            start();
        }
    }

    /**
     * 抓弹幕 wss。
     * <p>
     * 账号态和游客态用两套浏览器上下文：
     * <ul>
     *   <li>账号态：按账号共用一个上下文（{@code DouYin-ws-<账号>}），注入的是本房间租到的账号 Cookie；</li>
     *   <li>游客态：用本房间自己的游客上下文，或直接复用数据刷新页已经抓到的那条（数据页本身就是游客）。</li>
     * </ul>
     */
    public static WebSocketModel getWss(DouYinRoom room, boolean login) {
        // 数据刷新阶段缓存的 wss 来自游客页，只有游客态能直接用
        WebSocketModel cached = getCachedWebcastWss(room);
        if (cached != null && (!login || isLoginCookie(cached.getCookie()))) {
            log.debug("{} 复用数据页缓存的弹幕 wss，跳过页面加载", room.getId());
            return cached;
        }
        if (login) {
            return browserGetWssUrl1(room, loginWsKey(room), DouYinAccountPool.leasedCookie(room));
        }
        // 游客态沿用开播时那次数据刷新页的游客 Cookie（没有就用干净的游客上下文）
        return browserGetWssUrl1(room, guestKey(room), room.getGuestCookie());
    }

    /**
     * @param cookieOverride 要注入的 Cookie；null 表示保持游客（不注入任何登录态）
     */
    private static WebSocketModel browserGetWssUrl1(DouYinRoom room, String browserKey, String cookieOverride) {
        long sta = System.currentTimeMillis();
        String roomUrl = room.getRoomUrl();
        WebSocketModel wss = new WebSocketModel();
        if (roomUrl == null || roomUrl.trim().isEmpty()) {
            log.error("直播间URL为空，无法发起请求");
            return wss;
        }
        MyBrowser myBrowser = PlaywrightBrowserFactory.getBrowser(browserKey, room.getSetting().getDelayIntervalSec() * 3000L, false);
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
            setRoomCookie(room, myBrowser, cookieOverride);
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
            // 页面导航后被抖音轮换的 ttwid/msToken 收回平台主 Cookie 池（游客上下文不带平台前缀，自动跳过）
            PlaywrightBrowserFactory.syncCookie(browserKey);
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
