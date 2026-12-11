package cn.zhangheng.douyin.browser;

import cn.hutool.core.util.StrUtil;
import cn.zhangheng.browser.bean.BrowserAPI;
import cn.zhangheng.browser.cookie.CookiePlatform;
import cn.zhangheng.browser.exception.PlaywrightErrorInfo;
import cn.zhangheng.browser.exception.PlaywrightExceptionParser;
import cn.zhangheng.browser.factory.MyBrowser;
import cn.zhangheng.browser.factory.PlaywrightBrowserFactory;
import cn.zhangheng.browser.util.BrowserUtil;
import cn.zhangheng.douyin.bean.DouYinRoom;
import cn.zhangheng.douyin.util.DouYinAPITools;
import cn.zhangheng.record.bean.Room;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.WebSocket;
import com.microsoft.playwright.options.WaitUntilState;
import com.zhangheng.util.ThrowableUtil;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static cn.zhangheng.douyin.browser.DouYinBrowserUtil.*;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/11/07 星期六 09:11
 * @version: 1.0
 * @description:
 */
@Slf4j
public class DouYinDataHandler {
    private final DouYinRoom room;
    private final DouYinAPITools api;
    private boolean isUseApi = true;
    @Getter
    private long requestCount = 0;

    private final String browserKey;
    private final String roomUrl;
    private boolean forceRefreshBrowser = false;
    /** 下一次抓页面优先用账号（开播那一下拉流），成功就跳过游客页 */
    private volatile boolean preferAccount = false;

    public DouYinDataHandler(DouYinRoom room) {
        this.room = room;
        this.api = new DouYinAPITools(Room.Platform.DouYin.getMainUrl());
        // 数据刷新一律用游客上下文：登录态只留给开播拉流和弹幕直连，
        // 否则同账号多房间时，每个刷新页自带的弹幕连接会互相顶号
        this.browserKey = guestKey(room);
        this.roomUrl = room.getRoomUrl();
    }

    /**
     * 开播那一次抓页面用账号（拿到 live_core_sdk_data 的拉流地址），之后照旧走游客。
     */
    public void preferAccountOnce() {
        this.preferAccount = true;
    }

    public boolean request() {
        // 校验房间URL有效性
        if (roomUrl == null || roomUrl.trim().isEmpty()) {
            log.error("直播间URL为空，无法发起请求");
            return false;
        }
        try {
            if (isUseApi) {
                String pageBody = api.fetchBody(room.getRoomUrl(), room.getRoomKey());
                Boolean is = extractRoomInfo(room, pageBody);
                if (Boolean.FALSE.equals(is)) return false;//异常:api获取未空
                if (is != null && !room.isLiving()) return true;//未开启直播
                if (is == null) {
                    isUseApi = false;//异常:api获取信息错误，可能被拦截，暂时停用API请求
                }
            }
            //api获取失败 或 开播了，使用浏览器获取更详细的信息
            return browserRequest();
        } finally {
            requestCount++;
        }
    }

    /**
     * 先按游客页抓一遍。游客页偶尔不主动发 enter 接口请求（拿不到拉流地址、录制就起不来），
     * 这时再用本房间租到的账号页兜底一次 —— 账号本来就只租给了这个直播间，不会顶号。
     */
    private boolean browserRequest() {
        boolean ok = false;
        boolean accountTried = false;
        if (preferAccount) {
            preferAccount = false;
            String leased = DouYinAccountPool.leasedCookie(room);
            if (StrUtil.isNotBlank(leased)) {
                accountTried = true;
                ok = doBrowserRequest(accountDataKey(room), leased, forceRefreshBrowser);
            }
        }
        if (!accountTried) {
            ok = doBrowserRequest(browserKey, null, forceRefreshBrowser);
        }
        if (forceRefreshBrowser) {
            forceRefreshBrowser = false;
        }
        if (!accountTried && needLoginFallback()) {
            String leased = DouYinAccountPool.leasedCookie(room);
            log.info("游客页面未拿到直播间接口地址，改用账号[{}]页面兜底一次：{}", room.getAccountId(), room.getId());
            ok = doBrowserRequest(accountDataKey(room), leased, false) || ok;
        }
        return ok;
    }

    /**
     * 要不要用账号页兜底：还没接口地址 + 本房间手里确实有租来的账号
     */
    private boolean needLoginFallback() {
        BrowserAPI api = room.getBrowserApi();
        if (api != null && api.getDataUrl() != null) {
            return false;
        }
        return StrUtil.isNotBlank(DouYinAccountPool.leasedCookie(room));
    }

    /**
     * 浏览器负责校验页面是否被验证码拦截、补全房间信息、拿直播间 enter 请求的 URL/请求头，顺手捕获弹幕 wss。
     * 监听器必须在 navigate 之前挂上，否则目标请求/WebSocket 很可能已经在页面加载阶段发生，
     * waitForRequest/waitForWebSocket 再注册就只能干等到超时。
     *
     * @param cookieOverride 注入的账号 Cookie；null 表示游客页
     */
    private boolean doBrowserRequest(String browserKey, String cookieOverride, boolean forceRefreshBrowser) {
        long sta = System.currentTimeMillis();
        boolean guest = StrUtil.isBlank(cookieOverride);
        // 游客脸用满次数就重建上下文换一张新的：把请求密度摊到多个游客身份上，降低被风控的概率
        boolean rotateGuest = guest && useGuestOnce(room);
        MyBrowser browser = PlaywrightBrowserFactory.getBrowser(browserKey,
                room.getSetting().getDelayIntervalSec() * 3000L, forceRefreshBrowser || rotateGuest);
        Page page = null;
        AtomicReference<Request> targetRequest = new AtomicReference<>();
        AtomicReference<WebSocket> targetWebSocket = new AtomicReference<>();
        CountDownLatch requestLatch = new CountDownLatch(1);
        CountDownLatch webSocketLatch = new CountDownLatch(1);
        Consumer<Request> requestHandler = request -> {
            if (request != null && request.url().startsWith(TARGET_REQUEST_PREFIX)
                    && targetRequest.compareAndSet(null, request)) {
                requestLatch.countDown();
            }
        };
        Consumer<WebSocket> webSocketHandler = webSocket -> {
            if (webSocket != null && webSocket.url().contains(TARGET_WSS)
                    && targetWebSocket.compareAndSet(null, webSocket)) {
                webSocketLatch.countDown();
            }
        };
        try {
            page = browser.newPage(null);
            setRoomCookie(room, browser, cookieOverride);
            // 先挂监听，再加载页面，避免漏掉最早的 enter 请求和弹幕 WebSocket
            page.onRequest(requestHandler);
            page.onWebSocket(webSocketHandler);
            // 导航到直播间页面
            boolean navigated = BrowserUtil.navigatePage(roomUrl, page, WaitUntilState.DOMCONTENTLOADED);
            if (!navigated) return false;

            // 每轮都完整解析页面：用于发现验证码，并在 API 被拦截时用页面重新确认房间信息
            boolean success = Boolean.TRUE.equals(extractRoomInfo(room, page));

            if (success && room.isLiving()) {
                // 直播间 enter 请求通常在页面加载后 4~6 秒才发出，给足第一段等待，命中后立即返回
                Request request = await(targetRequest, requestLatch, 6_000);
                if (request == null) {
                    // 页面可能还在触发接口，重新读取一次状态，确认不是验证码/未开播后再 reload 一次
                    success = Boolean.TRUE.equals(extractRoomInfo(room, page));
                    request = targetRequest.get();
                    if (request == null && success && room.isLiving()) {
                        log.info("页面未捕获到直播间接口请求，重新监听！");
                        page.reload(new Page.ReloadOptions().setTimeout(8_000).setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                        request = await(targetRequest, requestLatch, 4_000);
                    }
                }
                if (request == null) {
                    log.warn("未能捕获直播间接口请求：{}", roomUrl);
                    success = false;
                } else {
                    getRequestApi(room, request);
                }
            }

            // 数据页已经建立了弹幕 WebSocket，直接缓存给弹幕线程，省掉第二次页面加载。
            // 游客页的 wss 只给游客态复用（弹幕线程会按是否有登录标记自行判断）
            if (room.isLiving() && targetWebSocket.get() != null) {
                cacheWebcastWss(room, browser, page, targetWebSocket.get());
            }
            if (guest) {
                // 记下这次开播用的游客 Cookie：本场没有账号租约时，弹幕就用这一份连
                String guestCookie = BrowserUtil.toCookieStr(page.context().cookies());
                if (StrUtil.isNotBlank(guestCookie)) {
                    room.setGuestCookie(guestCookie);
                }
            }

            navigateAfterHandle(browser);
            return success;
        } catch (PlaywrightException e1) {
            PlaywrightErrorInfo errorInfo = PlaywrightExceptionParser.parse(e1);
            log.error("处理直播间[{}]时浏览器发生异常:{}", roomUrl, errorInfo.toSimpleString());
        } catch (Throwable e) {
            log.error("处理直播间[{}]时发生异常,{}", roomUrl, ThrowableUtil.getAllCauseMessage(e));
        } finally {
            if (page != null) {
                try {
                    page.offRequest(requestHandler);
                } catch (Exception ignored) {
                }
                try {
                    page.offWebSocket(webSocketHandler);
                } catch (Exception ignored) {
                }
            }
            // 游客上下文不回写 Cookie（平台池只收登录态）；登录态兜底页会把轮换值收回池里
            PlaywrightBrowserFactory.syncCookie(browserKey);
            browser.closePage(page);
            if (browser.getContent().getPageCount() % 50 == 0) {
                forceRefreshBrowser = true;
                isUseApi = true;
            }
            log.debug("直播间[{}]浏览器信息获取耗时 {}ms", room.getId(), System.currentTimeMillis() - sta);
        }
        return false;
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


}
