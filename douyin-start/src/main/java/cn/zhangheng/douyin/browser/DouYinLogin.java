package cn.zhangheng.douyin.browser;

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
 * 抖音扫码登录：实现 {@link LoginSite}，具体流程交给 {@link LoginFlow}。
 * <p>
 * 登录成功会把 Cookie 同时写到 {@code cookie/DouYin.cookie}（最新）和
 * {@code cookie/DouYin-<账号>.cookie}（快照），配置里写 {@code file:cookie/DouYin.cookie} 即可一直用最新登录态。
 *
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/05/15 星期五 03:26
 * @version: 1.0
 * @description: 抖音登录
 */
public class DouYinLogin implements LoginSite {

    public static void main(String[] args) {
        open();
    }

    public static String open() {
        return LoginFlow.run(new DouYinLogin());
    }

    @Override
    public CookiePlatform platform() {
        return CookiePlatform.DouYin;
    }

    @Override
    public String homeUrl() {
        return "https://www.douyin.com/";
    }

    @Override
    public Browser.NewContextOptions contextOptions(String userAgent) {
        return DouYinBrowserUtil.buildDouyinPcContextOptions(userAgent);
    }

    @Override
    public String initScript() {
        return DouYinBrowserUtil.getDouyinFingerprintScript();
    }

    @Override
    public boolean isLoggedIn(BrowserContext context, Page page) {
        try {
            List<Cookie> cookies = context.cookies();
            for (Cookie cookie : cookies) {
                if (("sessionid".equals(cookie.name) || "sessionid_ss".equals(cookie.name))
                        && StrUtil.isNotBlank(cookie.value)) {
                    return true;
                }
            }
        } catch (Exception ignored) {
            // 页面跳转中读取 Cookie 失败，继续看页面元素
        }
        try {
            return page.querySelector("span[data-e2e='live-avatar']") != null;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public String userInfoUrl() {
        return "https://www.douyin.com/user/self";
    }

    @Override
    public String extractUser(BrowserContext context, Page page) {
        return getUser(page);
    }

    public static String getUser(Page page) {
        try {
            String nickname = page.textContent("div[data-e2e='user-info'] div h1 span");
            String id = page.textContent("div[data-e2e='user-info'] p span");
            if (StrUtil.isBlank(nickname)) {
                return null;
            }
            String account = StrUtil.isBlank(id) ? "" : id.substring(id.indexOf("：") + 1);
            return StrUtil.isBlank(account) ? nickname.trim() : nickname.trim() + "-" + account.trim();
        } catch (Exception e) {
            return null;
        }
    }
}
