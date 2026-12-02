package cn.zhangheng.bilibili.util;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import cn.zhangheng.record.okhttp.OkHttpUtil;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * B站游客 Cookie。
 * <p>
 * 直播间没有配置 Cookie 时，用指纹接口获取一组游客标识，保证对外请求始终带 Cookie。
 * 游客 Cookie 只用于匿名访问，不包含登录态；获取失败时也会生成一组本地随机标识，避免 Cookie 为空。
 *
 * @author: ZhangHeng
 */
public final class BiliCookieUtil {

    private static final long CACHE_MILLIS = 6 * 60 * 60 * 1000L;
    private static volatile String cachedCookie;
    private static volatile long cachedAt;

    private BiliCookieUtil() {
    }

    /**
     * 获取可直接放进 Cookie 请求头的游客 Cookie，保证非空。
     */
    public static String getGuestCookie() {
        long now = System.currentTimeMillis();
        if (StrUtil.isNotBlank(cachedCookie) && now - cachedAt < CACHE_MILLIS) {
            return cachedCookie;
        }
        synchronized (BiliCookieUtil.class) {
            if (StrUtil.isNotBlank(cachedCookie) && System.currentTimeMillis() - cachedAt < CACHE_MILLIS) {
                return cachedCookie;
            }
            String cookie = fetchGuestCookie();
            cachedCookie = cookie;
            cachedAt = System.currentTimeMillis();
            return cookie;
        }
    }

    private static String fetchGuestCookie() {
        try {
            Map<String, String> header = new HashMap<>();
            header.put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36");
            header.put("Referer", "https://www.bilibili.com/");
            String body = OkHttpUtil.getResponseBody("https://api.bilibili.com/x/frontend/finger/spi", header);
            if (JSONUtil.isTypeJSON(body)) {
                JSONObject json = JSONUtil.parseObj(body);
                if (json.getInt("code", -1) == 0) {
                    JSONObject data = json.getJSONObject("data");
                    if (data != null) {
                        String b3 = data.getStr("b_3");
                        String b4 = data.getStr("b_4");
                        if (StrUtil.isNotBlank(b3) && StrUtil.isNotBlank(b4)) {
                            return "buvid3=" + b3 + "; buvid4=" + b4 + "; b_nut=" + (System.currentTimeMillis() / 1000);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            // 网络或风控失败时继续走本地随机兜底
        }
        String uuid = UUID.randomUUID().toString().toUpperCase();
        return "buvid3=" + uuid + "infoc; buvid4=" + uuid + "infoc";
    }
}
