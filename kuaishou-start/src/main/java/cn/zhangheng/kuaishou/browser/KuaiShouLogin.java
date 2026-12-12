package cn.zhangheng.kuaishou.browser;

import cn.hutool.core.util.StrUtil;
import cn.zhangheng.browser.cookie.CookiePlatform;
import cn.zhangheng.browser.login.LoginFlow;
import cn.zhangheng.browser.login.LoginSite;
import cn.zhangheng.browser.util.BrowserUtil;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.Cookie;
import com.microsoft.playwright.options.WaitUntilState;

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
        String uid = null;
        try {
            for (Cookie cookie : context.cookies()) {
                if ("userId".equals(cookie.name) && StrUtil.isNotBlank(cookie.value) && !"0".equals(cookie.value)) {
                    uid = cookie.value;
                }
            }
        } catch (Exception ignored) {
            // 取不到就交给调用方用时间戳命名
        }
        if (StrUtil.isBlank(uid)) {
            return null;
        }
        // Cookie 里只有 userId 没有昵称，昵称只能去个人主页读一次；读不到就退回 uid 命名
        String nickname = readNickname(page, uid);
        return StrUtil.isNotBlank(nickname) ? nickname + "-" + uid : "uid-" + uid;
    }

    /**
     * 打开 {@code /profile/<userId>} 读页面标题当昵称。
     * <p>
     * 面板选 Cookie 时要显示「谁的账号」，只有 userId 认不出来；标题格式一般是
     * 「昵称的主页 - 快手」，取不到（风控页/未登录跳转）就安静返回 null。
     */
    private static String readNickname(Page page, String uid) {
        try {
            String url = "https://live.kuaishou.com/profile/" + uid;
            if (!BrowserUtil.navigatePage(url, page, WaitUntilState.DOMCONTENTLOADED, 20_000)) {
                return null;
            }
            Thread.sleep(1500);
            String nickname = cleanTitle(page.title());
            if (StrUtil.isBlank(nickname)) {
                nickname = cleanTitle(page.getAttribute("meta[property='og:title']", "content"));
            }
            return StrUtil.isBlank(nickname) ? null : nickname;
        } catch (Exception e) {
            return null;
        }
    }

    /** 去掉「的主页 - 快手」这类站点后缀；结果里还带平台名说明是通用标题，不能当昵称 */
    private static String cleanTitle(String title) {
        if (StrUtil.isBlank(title)) {
            return null;
        }
        String text = title.trim()
                .replaceAll("\\s*[-|_–—]\\s*快手.*$", "")
                .replaceAll("的主页$", "")
                .trim();
        if (StrUtil.isBlank(text) || text.contains("快手")) {
            return null;
        }
        return text;
    }
}
