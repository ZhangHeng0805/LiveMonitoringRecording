package cn.zhangheng.browser.login;

import cn.zhangheng.browser.cookie.CookiePlatform;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;

/**
 * 一个平台的登录站点描述：打开哪个页面、怎么判断登录成功、怎么取账号名。
 * <p>
 * 三个平台的流程完全一样，差别只有这一组参数，所以统一交给 {@link LoginFlow} 跑，
 * 以后加平台只要再实现一份本接口。
 *
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/12/11 星期五
 * @version: 1.0
 * @description: 登录站点
 */
public interface LoginSite {

    /** 归属平台 */
    CookiePlatform platform();

    /** 登录首页 */
    String homeUrl();

    /** 上下文参数（UA、视口、时区等，各平台可以不一样） */
    Browser.NewContextOptions contextOptions(String userAgent);

    /** 反检测脚本，可空 */
    default String initScript() {
        return null;
    }

    /**
     * 是否已经登录。
     * <p>
     * 优先看 Cookie（各平台登录成功后都会写入固定名字的 Cookie），
     * 拿不到再退回看页面元素，避免只依赖易变的 DOM 选择器。
     */
    boolean isLoggedIn(BrowserContext context, Page page);

    /** 取账号名的页面地址，可空（为空表示不额外跳转） */
    default String userInfoUrl() {
        return null;
    }

    /** 从页面/Cookie 里取账号标识，取不到返回 null（会退化成时间戳命名） */
    String extractUser(BrowserContext context, Page page);

    /** 最长等待登录秒数 */
    default int maxWaitSec() {
        return BrowserLogin.maxWaitTimeSec;
    }
}
