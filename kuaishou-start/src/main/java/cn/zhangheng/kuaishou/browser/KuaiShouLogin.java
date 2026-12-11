package cn.zhangheng.kuaishou.browser;

import cn.hutool.core.util.StrUtil;
import cn.zhangheng.browser.cookie.CookiePlatform;
import cn.zhangheng.browser.login.LoginFlow;
import cn.zhangheng.browser.login.LoginSite;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.Cookie;

import java.util.List;

/**
 * 快手扫码登录：补齐三个平台里缺的那一个。
 * <p>
 * 登录判定不依赖易变的 DOM：快手登录成功后 passport 会下发 {@code passToken}，
 * 同时 {@code userId} 变成真实用户 id（游客是 0），这两个一起看足够稳。
 * 登录结束后 Cookie 写到 {@code cookie/KuaiShou.cookie}，配置里
 * {@code Cookie.KuaiShou=file:cookie/KuaiShou.cookie} 即可。
 *
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/12/11 星期五
 * @version: 1.0
 * @description: 快手登录
 */
public class KuaiShouLogin implements LoginSite {

    public static void main(String[] args) {
        open();
    }

    public static String open() {
        return LoginFlow.run(new KuaiShouLogin());
    }

    @Override
    public CookiePlatform platform() {
        return CookiePlatform.KuaiShou;
    }

    @Override
    public String homeUrl() {
        return "https://live.kuaishou.com/";
    }

    @Override
    public Browser.NewContextOptions contextOptions(String userAgent) {
        return new Browser.NewContextOptions()
                .setUserAgent(userAgent)
                .setLocale("zh-CN")
                .setTimezoneId("Asia/Shanghai")
                .setViewportSize(1440, 900);
    }

    @Override
    public boolean isLoggedIn(BrowserContext context, Page page) {
        try {
            List<Cookie> cookies = context.cookies();
            boolean passToken = false;
            boolean realUser = false;
            for (Cookie cookie : cookies) {
                if ("passToken".equals(cookie.name) && StrUtil.isNotBlank(cookie.value)) {
                    passToken = true;
                }
                if ("userId".equals(cookie.name) && StrUtil.isNotBlank(cookie.value) && !"0".equals(cookie.value)) {
                    realUser = true;
                }
            }
            return passToken && realUser;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public String extractUser(BrowserContext context, Page page) {
        try {
            for (Cookie cookie : context.cookies()) {
                if ("userId".equals(cookie.name) && StrUtil.isNotBlank(cookie.value) && !"0".equals(cookie.value)) {
                    return "uid-" + cookie.value;
                }
            }
        } catch (Exception ignored) {
            // 取不到就交给调用方用时间戳命名
        }
        return null;
    }
}
