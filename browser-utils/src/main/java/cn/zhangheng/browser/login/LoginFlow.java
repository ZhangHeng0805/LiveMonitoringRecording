package cn.zhangheng.browser.login;

import cn.hutool.core.util.StrUtil;
import cn.zhangheng.browser.cookie.CookieJar;
import cn.zhangheng.browser.cookie.CookiePlatform;
import cn.zhangheng.browser.header.BrowserHeader;
import cn.zhangheng.browser.header.BrowserHeaderStore;
import cn.zhangheng.browser.util.BrowserUtil;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.options.Cookie;
import lombok.extern.slf4j.Slf4j;

import java.util.List;

/**
 * 统一的浏览器扫码登录流程：打开首页 → 轮询登录态 → 取账号 → 保存 Cookie。
 * <p>
 * 保存结果：
 * <ul>
 *   <li>{@code cookie/<Platform>.cookie}：最近一次登录，配置里写
 *       {@code Cookie.DouYin=file:cookie/DouYin.cookie} 就能一直指到最新；</li>
 *   <li>{@code cookie/<Platform>-<账号>.cookie}：账号快照，换号时不会互相覆盖；</li>
 *   <li>{@code cookie/<Platform>.json}：账号、保存时间，便于排障。</li>
 * </ul>
 * 登录成功即写入进程内 Cookie 池，正在跑的直播间下一轮注入就会用上新 Cookie，不必重启程序。
 *
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/12/11 星期五
 * @version: 1.0
 * @description: 统一浏览器登录流程
 */
@Slf4j
public final class LoginFlow {

    private LoginFlow() {
    }

    /**
     * 跑一次登录
     *
     * @param site 平台站点描述
     * @return 保存成功的 Cookie 串；用户取消/超时/失败返回 null
     */
    public static String run(LoginSite site) {
        CookiePlatform platform = site.platform();
        System.out.println("===== 正在打开 " + platform.getFilePrefix() + " 网页版：" + site.homeUrl() + " =====");
        System.out.println("===== 请在浏览器窗口里完成扫码/密码登录，最长等待 " + site.maxWaitSec() + " 秒 =====");

        try (Playwright playwright = Playwright.create();
             Browser browser = playwright.chromium().launch(BrowserUtil.getLaunchOptions(false))) {

            // 登录用「平台级固定身份」：同一个平台每次登录沿用同一张脸，
            // 这样登录签发的 ttwid/msToken 和之后直播间上下文的 UA 属于同一套指纹
            BrowserHeader header = BrowserHeaderStore.getOrCreate(BrowserHeaderStore.platformKey(platform.getFilePrefix()));
            Browser.NewContextOptions options = site.contextOptions(header.getUserAgent());
            // 各平台只声明自己关心的项（视口/语言等），Client Hints 与 UA 统一由 header 收口，
            // 避免登录页看到的 UA 和 sec-ch-ua 版本对不上
            header.applyTo(options);
            BrowserContext context = browser.newContext(options);
            Page page = context.newPage();
            String initScript = site.initScript();
            if (StrUtil.isNotBlank(initScript)) {
                page.addInitScript(initScript);
            }

            if (!BrowserUtil.navigatePage(site.homeUrl(), page, com.microsoft.playwright.options.WaitUntilState.DOMCONTENTLOADED)) {
                System.err.println("首页打开失败，请检查网络后重试");
                return null;
            }

            if (!awaitLogin(site, context, page)) {
                System.err.println("登录超时，未检测到登录状态，浏览器关闭！");
                return null;
            }
            System.out.println("===== " + platform.getFilePrefix() + " 登录成功 =====");

            String user = null;
            String userInfoUrl = site.userInfoUrl();
            if (StrUtil.isNotBlank(userInfoUrl)) {
                try {
                    BrowserUtil.navigatePage(userInfoUrl, page, com.microsoft.playwright.options.WaitUntilState.DOMCONTENTLOADED);
                    Thread.sleep(1500);
                    user = site.extractUser(context, page);
                } catch (Exception e) {
                    log.warn("读取账号信息失败：{}", e.getMessage());
                }
            } else {
                user = site.extractUser(context, page);
            }
            if (StrUtil.isBlank(user)) {
                user = String.valueOf(System.currentTimeMillis());
                System.out.println("未取到账号名，用时间戳命名：" + user);
            } else {
                System.out.println("登录账号：" + user);
            }

            List<Cookie> cookies = context.cookies();
            String cookieStr = BrowserUtil.toCookieStr(cookies);
            if (StrUtil.isBlank(cookieStr)) {
                System.err.println("没有读到任何 Cookie，登录未生效");
                return null;
            }

            // 同时落盘「最新」与「账号快照」，并写进进程内 Cookie 池（运行中的直播间可直接复用）
            CookieJar.put(platform, cookieStr, user, true);
            System.out.println("\n已保存（最新）：" + CookieJar.COOKIE_DIR + "/" + platform.getFilePrefix() + CookieJar.COOKIE_SUFFIX);
            System.out.println("已保存（快照）：" + CookieJar.COOKIE_DIR + "/" + platform.getFilePrefix()
                    + "-<账号ID>" + CookieJar.COOKIE_SUFFIX + "（同名 .json 记昵称）");
            System.out.println("配置写法：" + platform.getConfigKey()
                    + "=file:" + CookieJar.COOKIE_DIR + "/" + platform.getFilePrefix() + CookieJar.COOKIE_SUFFIX);
            System.out.println("\n登录信息 获取完成！");
            return cookieStr;
        } catch (Exception e) {
            log.error("登录流程异常：{}", e.getMessage(), e);
            return null;
        }
    }

    /**
     * 轮询登录态：每秒看一眼，页面被用户关掉就当作取消
     */
    private static boolean awaitLogin(LoginSite site, BrowserContext context, Page page) {
        int maxWait = Math.max(30, site.maxWaitSec());
        for (int i = 0; i < maxWait; i++) {
            try {
                if (page.isClosed()) {
                    return false;
                }
                if (site.isLoggedIn(context, page)) {
                    // 登录瞬间 Cookie 可能还在下发，稍等一下再取
                    Thread.sleep(1200);
                    return true;
                }
            } catch (Exception e) {
                // 页面跳转过程中取元素会抛异常，属于正常现象，继续等
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }
}
