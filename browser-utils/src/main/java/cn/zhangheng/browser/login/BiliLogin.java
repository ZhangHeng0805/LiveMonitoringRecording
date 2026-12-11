package cn.zhangheng.browser.login;

import cn.hutool.core.util.StrUtil;
import cn.zhangheng.browser.cookie.CookiePlatform;
import cn.zhangheng.browser.util.BrowserUtil;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.Cookie;

import java.util.List;

/**
 * B站扫码登录：实现 {@link LoginSite}，具体流程交给 {@link LoginFlow}。
 *
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/05/15 星期五 03:26
 * @version: 1.0
 * @description: B站登录
 */
public class BiliLogin implements LoginSite {

    public static void main(String[] args) {
        open();
    }

    public static String open() {
        return LoginFlow.run(new BiliLogin());
    }

    @Override
    public CookiePlatform platform() {
        return CookiePlatform.Bili;
    }

    @Override
    public String homeUrl() {
        return "https://www.bilibili.com/";
    }

    @Override
    public Browser.NewContextOptions contextOptions(String userAgent) {
        return new Browser.NewContextOptions()
                .setUserAgent(userAgent)
                .setLocale("zh-CN")
                .setTimezoneId("Asia/Shanghai");
    }

    @Override
    public boolean isLoggedIn(BrowserContext context, Page page) {
        try {
            List<Cookie> cookies = context.cookies();
            for (Cookie cookie : cookies) {
                if ("SESSDATA".equals(cookie.name) && StrUtil.isNotBlank(cookie.value)) {
                    return true;
                }
            }
        } catch (Exception ignored) {
            // 页面跳转中读取 Cookie 失败，继续看页面元素
        }
        try {
            return page.querySelector("div.bili-avatar") != null;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public String extractUser(BrowserContext context, Page page) {
        try {
            String userUrl = page.getAttribute("a[class='header-entry-avatar']", "href");
            if (StrUtil.isBlank(userUrl)) {
                return null;
            }
            if (userUrl.startsWith("//")) {
                userUrl = "https:" + userUrl;
            }
            if (!BrowserUtil.navigatePage(userUrl, page, com.microsoft.playwright.options.WaitUntilState.DOMCONTENTLOADED)) {
                return null;
            }
            Thread.sleep(1200);
            String id = userUrl.substring(userUrl.lastIndexOf("/") + 1);
            String nickname = page.textContent("div[class='nickname']");
            return StrUtil.isBlank(nickname) ? id : nickname.trim() + "-" + id;
        } catch (Exception e) {
            return null;
        }
    }
}
