package cn.zhangheng.douyin.util;

import cn.hutool.core.text.UnicodeUtil;
import cn.hutool.core.util.RandomUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import cn.zhangheng.browser.cookie.CookieJar;
import cn.zhangheng.browser.cookie.CookiePlatform;
import cn.zhangheng.browser.header.BrowserHeader;
import cn.zhangheng.browser.header.BrowserHeaderStore;
import cn.zhangheng.douyin.browser.DouYinAccountPool;
import cn.zhangheng.record.bean.Room;
import cn.zhangheng.record.health.RiskControlMonitor;
import cn.zhangheng.record.okhttp.OkHttpUtil;
import cn.zhangheng.record.util.HttpHeaderUtil;
import com.zhangheng.util.ThrowableUtil;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Response;

import java.io.IOException;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/05/09 星期六 04:51
 * @version: 1.0
 * @description:
 */
@Slf4j
public class DouYinAPITools {
    private String cookie;
    private final HttpHeaderUtil headerUtil;
    /**
     * 这一条链路自己的浏览器身份：UA、sec-ch-ua、Accept-Language 都从它来。
     * 实例创建后不再换 UA —— 原来每 50~100 次请求 refresh() 会换一次 UA，
     * 而 Cookie（含 ttwid）不换，等于自己制造「指纹与 token 不匹配」。
     */
    private final BrowserHeader header;
    private final AtomicInteger count = new AtomicInteger(0);
    /**
     * 登录 Cookie 只做兜底：全局限制重试频率，避免几十个房间同时被拦时
     * 一起拿同一个账号的登录态去打接口，反倒把账号送进风控。
     */
    private static final AtomicLong LAST_POOL_AT = new AtomicLong(0);
    private static final long POOL_MIN_INTERVAL_MS = 5_000L;
    /**
     * 账号级冷却：某个账号兜底失败（仍被拦）就冷 10 分钟，别反复拿同一个号去试探风控。
     * 全局 5 秒限速只防「并发」，防不住「同一个号被不同房间轮流打」。
     */
    private static final long ACCOUNT_COOLDOWN_MS = 10 * 60_000L;
    private static final Map<String, Long> ACCOUNT_COOLING = new java.util.concurrent.ConcurrentHashMap<>();
    /**
     * 进程级游客 Cookie：按 UA 分开缓存。游客 Cookie 里的 ttwid 和签发它的 UA 是一套指纹，
     * 换个 UA 就得重新取一份，不能拿 A 脸的 Cookie 配 B 脸的请求头。
     */
    private static final Map<String, GuestCookie> GUEST_COOKIES = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long GUEST_COOKIE_TTL_MS = 30 * 60_000L;
    private int refreshCount;

    private static final class GuestCookie {
        private final String cookie;
        private final long at;

        private GuestCookie(String cookie) {
            this.cookie = cookie;
            this.at = System.currentTimeMillis();
        }

        private boolean expired() {
            return System.currentTimeMillis() - at >= GUEST_COOKIE_TTL_MS;
        }
    }

    /**
     * 取一份游客 Cookie（同一个 UA 30 分钟内复用）。
     */
    public static String guestCookie() {
        return guestCookie(null);
    }

    /**
     * 取与指定身份配套的游客 Cookie：页面用哪张脸，就去那张脸下签发的游客 Cookie。
     * 传 null 时使用进程级默认身份。
     */
    public static String guestCookie(BrowserHeader header) {
        BrowserHeader target = header == null ? BrowserHeaderStore.platformHeader(CookiePlatform.DouYin.getFilePrefix()) : header;
        String key = target.getUserAgent();
        GuestCookie cached = GUEST_COOKIES.get(key);
        if (cached != null && !cached.expired()) {
            return cached.cookie;
        }
        return refreshGuestCookie(target);
    }

    private static synchronized String refreshGuestCookie(BrowserHeader header) {
        String key = header.getUserAgent();
        GuestCookie cached = GUEST_COOKIES.get(key);
        if (cached != null && !cached.expired()) {
            return cached.cookie;
        }
        DouYinAPITools guest = new DouYinAPITools(Room.Platform.DouYin.getMainUrl(), header);
        String cookie = guest.cookie;
        if (StrUtil.isNotBlank(cookie)) {
            GUEST_COOKIES.put(key, new GuestCookie(cookie));
        }
        return cookie;
    }

    public int getCount() {
        return count.get();
    }

    public DouYinAPITools(String domain) {
        this(domain, BrowserHeaderStore.platformHeader(CookiePlatform.DouYin.getFilePrefix()));
    }

    public DouYinAPITools(String domain, BrowserHeader header) {
        this.header = header == null ? BrowserHeader.random() : header;
        this.headerUtil = new HttpHeaderUtil(domain);
        applyHeader();
        refresh();
    }

    /** 把统一身份写进请求头：UA、Client Hints、语言一次性对齐 */
    private void applyHeader() {
        headerUtil.getHeaders().putAll(this.header.requestHeaders());
    }

    public String fetchCookie() {
        headerUtil.removeCookie();
        try (Response response = OkHttpUtil.getResponse(headerUtil.getDomain(), headerUtil.getHeaders())) {
            return OkHttpUtil.parseResponseCookie(response);
        } catch (Exception e) {
            log.error("刷新cookie错误:{}", ThrowableUtil.getAllCauseMessage(e));
        }
        return null;
    }

    /**
     * 抓页面正文。
     * <p>
     * Cookie 策略：<b>默认用游客 Cookie</b>（首页现场取的那份，免费、不影响账号）；
     * 只有游客态被拦（空 body / 验证页，正文里不含房间数据）时，才临时拿 Cookie 池里的
     * 登录态重试一次。登录 Cookie 用得越少，账号被风控的概率越低，所以不做「全程登录态」。
     */
    public synchronized String fetchBody(String url) {
        return fetchBody(url, null);
    }

    /**
     * @param roomKey 调用方房间 key，用于风控命中按房间统计；接口兜底/作品解析传 null 只计入全局
     */
    public synchronized String fetchBody(String url, String roomKey) {
        String body = doFetch(url, cookie, roomKey);
        if (!blocked(body)) {
            return body;
        }
        // 走到这里说明游客态已经被拦：先记一次命中，让风控统计能看见接口侧的拦截
        RiskControlMonitor.record(Room.Platform.DouYin, roomKey, riskKind(body), "接口被拦：" + brief(url));
        String guest = cookie;
        String poolCookie = pickLoginCookie(guest);
        if (StrUtil.isBlank(poolCookie)) {
            log.debug("游客 Cookie 被拦截，但没有可用的空闲账号（占用中/冷却中/未登录），保持游客结果");
            return body;
        }
        long now = System.currentTimeMillis();
        long last = LAST_POOL_AT.get();
        if (now - last < POOL_MIN_INTERVAL_MS) {
            log.debug("登录 Cookie 兜底冷却中（还剩 {}ms），本次维持游客结果",
                    POOL_MIN_INTERVAL_MS - (now - last));
            return body;
        }
        if (!LAST_POOL_AT.compareAndSet(last, now)) {
            return body;
        }
        log.info("游客 Cookie 被拦截，改用空闲账号 Cookie 重试一次（仅在拦截时触发）");
        String retry = doFetch(url, poolCookie, roomKey);
        if (!blocked(retry)) {
            return retry;
        }
        // 账号也被拦：冷 10 分钟，期间不再拿它去兜底
        String accountId = CookiePlatform.DouYin.accountId(poolCookie);
        if (StrUtil.isNotBlank(accountId)) {
            ACCOUNT_COOLING.put(accountId, now + ACCOUNT_COOLDOWN_MS);
            log.warn("账号[{}]接口兜底仍被拦截，冷却 {} 分钟后再用", accountId, ACCOUNT_COOLDOWN_MS / 60_000L);
        }
        RiskControlMonitor.record(Room.Platform.DouYin, roomKey, riskKind(retry), "账号兜底仍被拦：" + brief(url));
        return body;
    }

    /** 区分拦截类型：验证码页 / 空内容，统计里分开看才知道是「抽风」还是「被风控」 */
    private static RiskControlMonitor.Kind riskKind(String body) {
        if (StrUtil.isNotBlank(body) && (body.contains("验证码") || body.contains("captcha") || body.contains("verify"))) {
            return RiskControlMonitor.Kind.CAPTCHA;
        }
        return RiskControlMonitor.Kind.EMPTY_BODY;
    }

    private static String brief(String url) {
        if (StrUtil.isBlank(url)) {
            return "";
        }
        return url.length() <= 80 ? url : url.substring(0, 80) + "...";
    }

    /**
     * 选一个可以拿去兜底的登录账号：
     * 优先 Cookie 池里最新那份，其次账号池里任意一个；跳过
     * <ul>
     *   <li>正在被直播间租用（弹幕）的账号 —— 同账号同时「看播 + 调接口」最容易被判异常；</li>
     *   <li>兜底失败进入冷却的账号；</li>
     *   <li>游客 Cookie 本身（没有 accountId）。</li>
     * </ul>
     */
    private static String pickLoginCookie(String guestCookie) {
        long now = System.currentTimeMillis();
        String poolCookie = CookieJar.get(CookiePlatform.DouYin);
        if (usableAccount(poolCookie, guestCookie, now)) {
            return poolCookie;
        }
        for (DouYinAccountPool.Account account : DouYinAccountPool.accounts()) {
            if (usableAccount(account.getCookie(), guestCookie, now)) {
                return account.getCookie();
            }
        }
        return null;
    }

    private static boolean usableAccount(String cookie, String guestCookie, long now) {
        if (StrUtil.isBlank(cookie) || cookie.equals(guestCookie)) {
            return false;
        }
        String accountId = CookiePlatform.DouYin.accountId(cookie);
        if (StrUtil.isBlank(accountId)) {
            return false;
        }
        Long until = ACCOUNT_COOLING.get(accountId);
        if (until != null && until > now) {
            return false;
        }
        return !DouYinAccountPool.isBusy(accountId);
    }

    /**
     * 真正的请求与解析；cookieBase 只影响本次请求头，不改变字段 cookie（游客 Cookie 仍是默认值）
     *
     * @param roomKey 仅用于风控统计归属，可为 null
     */
    private String doFetch(String url, String cookieBase, String roomKey) {
        // 注意别再写成 cookie + "..."：cookie 为 null 时会拼出 "null; __ac_nonce=..."
        StringBuilder cookieStr = new StringBuilder();
        if (StrUtil.isNotBlank(cookieBase)) {
            cookieStr.append(cookieBase.trim());
            if (!cookieBase.trim().endsWith(";")) {
                cookieStr.append("; ");
            }
        }
        cookieStr.append("__ac_nonce=0123407cc00a9e438deb4; msToken=").append(msToken());
        headerUtil.setCookie(cookieStr.toString());
        try (Response response = OkHttpUtil.getResponse(url, headerUtil.getHeaders())) {
            int code = response.code();
            if (code == 429 || code == 403) {
                // 平台直接拒绝：这是最明确的风控信号，比「body 里没数据」更可信
                RiskControlMonitor.record(Room.Platform.DouYin, roomKey,
                        RiskControlMonitor.Kind.HTTP_BLOCKED, "HTTP " + code + " " + brief(url));
            }
            Map<String, String> query = OkHttpUtil.streamExtractSegments(response, Arrays.asList(
                    new OkHttpUtil.SegmentRule("title", "<title>", "</title>", 1),
                    new OkHttpUtil.SegmentRule("body", "\\\"homeStore\\\":", ",\\\"emojiList\\\":", 2)
            ));
            return "<title>" + query.get("title") + "</title>" + query.get("body");
//            return OkHttpUtil.streamSubstringByFlag(response, "\\\"homeStore\\\":", ",\\\"emojiList\\\":", 2);
//            if (!response.isSuccessful()) {
//                throw new IOException("http code:" + response.code());
//            }
//            return response.body() != null ? response.body().string() : null;
        } catch (IOException e) {
            log.error("请求失败！{}", ThrowableUtil.getAllCauseMessage(e));
        } finally {
            count.incrementAndGet();
            if (getCount() % refreshCount == 0) {
                refresh();
            }
        }
        return "";
    }

    /**
     * 是否被拦：空 body、缺标题、或正文里没有直播间/作品数据结构（验证码、风控页都属于这种）
     */
    private boolean blocked(String body) {
        if (StrUtil.isBlank(body) || body.length() < 500) {
            return true;
        }
        return !body.contains("roomStore") && !body.contains("homeStore") && !body.contains("noteStore");
    }

    private void refresh() {
        refreshCount = RandomUtil.randomInt(50, 100);
        // 只在构造时定一次身份；后续 refresh 只换 Cookie，UA 与 Client Hints 保持不变
        applyHeader();
        String fetchCookie = fetchCookie();
        if (fetchCookie != null) {
            cookie = fetchCookie;
        } else {
            log.warn("获取cookie为null");
        }
    }


    public static JSONObject extractRoomJson(String pageBody) {
        String sub1 = pageBody.substring(pageBody.lastIndexOf("\\\"roomStore\\\":") + 14);
        int endIndex = sub1.indexOf(",\\\"emojiList\\\":");
        String sub2 = sub1.substring(0, endIndex > 0 ? endIndex : sub1.length());
        String rep = sub2.replace("\\\"", "\"").replace("\\\"", "\"");
        String json = UnicodeUtil.toString(rep) + "}";
        return JSONUtil.parseObj(json);
    }

    private static String msToken() {
        return RandomUtil.randomString("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_", 182);
    }

    public static void main(String[] args) {
//        String roomID = "622216334529";
//        String roomID = "208823316033";
        String domain = "https://live.douyin.com/";
//        String domain = "https://www.douyin.com/";
//        String url = "https://www.douyin.com/note/7694202898867991537";
        String url = "https://live.douyin.com/381351302222";
        DouYinAPITools utils = new DouYinAPITools(domain);
        System.out.println(utils.cookie);
//        System.out.println(utils.headers);
        String x = utils.fetchBody(url);
        System.out.println(x.length());
        System.out.println(x);
        System.out.println(DouYinAPITools.extractRoomJson(x).toStringPretty());
//        System.out.println(extractRoomJson(x).toStringPretty());
//        utils.refresh();
//        System.out.println(utils.getCookie());

    }
}
