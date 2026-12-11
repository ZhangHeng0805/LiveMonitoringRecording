package cn.zhangheng.douyin.util;

import cn.hutool.core.text.UnicodeUtil;
import cn.hutool.core.util.RandomUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import cn.zhangheng.browser.cookie.CookieJar;
import cn.zhangheng.browser.cookie.CookiePlatform;
import cn.zhangheng.common.util.UserAgentUtil;
import cn.zhangheng.record.bean.Room;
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
    private final AtomicInteger count = new AtomicInteger(0);
    private static final UserAgentUtil userAgentUtil = UserAgentUtil.create(true);
    /**
     * 登录 Cookie 只做兜底：全局限制重试频率，避免几十个房间同时被拦时
     * 一起拿同一个账号的登录态去打接口，反倒把账号送进风控。
     */
    private static final AtomicLong LAST_POOL_AT = new AtomicLong(0);
    private static final long POOL_MIN_INTERVAL_MS = 5_000L;
    /**
     * 进程级游客 Cookie。作品解析这类「只读、不需要身份」的请求共用这一份，
     * 既不用每篇作品重新访问一次首页，也不会动用任何登录账号。
     */
    private static volatile String GUEST_COOKIE;
    private static volatile long GUEST_COOKIE_AT = 0L;
    private static final long GUEST_COOKIE_TTL_MS = 30 * 60_000L;
    private int refreshCount;

    /**
     * 取一份游客 Cookie（30 分钟内复用）。给作品解析等不需要登录态的页面/接口用。
     */
    public static String guestCookie() {
        String cached = GUEST_COOKIE;
        if (StrUtil.isNotBlank(cached) && System.currentTimeMillis() - GUEST_COOKIE_AT < GUEST_COOKIE_TTL_MS) {
            return cached;
        }
        return refreshGuestCookie();
    }

    private static synchronized String refreshGuestCookie() {
        String cached = GUEST_COOKIE;
        if (StrUtil.isNotBlank(cached) && System.currentTimeMillis() - GUEST_COOKIE_AT < GUEST_COOKIE_TTL_MS) {
            return cached;
        }
        DouYinAPITools guest = new DouYinAPITools(Room.Platform.DouYin.getMainUrl());
        String cookie = guest.cookie;
        if (StrUtil.isNotBlank(cookie)) {
            GUEST_COOKIE = cookie;
            GUEST_COOKIE_AT = System.currentTimeMillis();
        }
        return cookie;
    }

    public int getCount() {
        return count.get();
    }

    public DouYinAPITools(String domain) {
        this.headerUtil = new HttpHeaderUtil(domain);
        refresh();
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
        String body = doFetch(url, cookie);
        if (!blocked(body)) {
            return body;
        }
        String guest = cookie;
        String poolCookie = CookieJar.get(CookiePlatform.DouYin);
        if (StrUtil.isBlank(poolCookie) || poolCookie.equals(guest)) {
            log.debug("游客 Cookie 被拦截，且 Cookie 池里没有可用的登录态，保持游客结果");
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
        log.info("游客 Cookie 被拦截，改用登录 Cookie 重试一次（仅在拦截时触发）");
        String retry = doFetch(url, poolCookie);
        if (!blocked(retry)) {
            return retry;
        }
        return body;
    }

    /**
     * 真正的请求与解析；cookieBase 只影响本次请求头，不改变字段 cookie（游客 Cookie 仍是默认值）
     */
    private String doFetch(String url, String cookieBase) {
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
        headerUtil.setUserAgent(userAgentUtil.get());
        headerUtil.setSecHeader();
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
