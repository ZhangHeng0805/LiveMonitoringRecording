package cn.zhangheng.browser.cookie;

import cn.hutool.core.util.StrUtil;

/**
 * Cookie 归属平台：决定 Cookie 存在哪个文件、往哪些域注入、以及什么算「已登录」。
 * <p>
 * 平台名与 {@code Room.Platform} 的枚举名保持一致（Bili / DouYin / KuaiShou），
 * 工厂里上下文 key 形如 {@code DouYin-123456}，可以直接从 key 前缀反推平台。
 *
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/12/11 星期五
 * @version: 1.0
 * @description: Cookie 平台定义
 */
public enum CookiePlatform {

    /** 抖音：网页版、直播间、iesdouyin 共用一套登录态 */
    DouYin("DouYin", "Cookie.DouYin",
            new String[]{".douyin.com", ".iesdouyin.com", "www.douyin.com", "live.douyin.com"},
            new String[]{"sessionid", "sessionid_ss", "sid_tt", "ttwid"},
            "https://www.douyin.com/"),

    /** 哔哩哔哩：配置项名是 Cookie.Bilibili，注意和文件前缀 Bili 不一样 */
    Bili("Bili", "Cookie.Bilibili",
            new String[]{".bilibili.com", "www.bilibili.com", "live.bilibili.com", "space.bilibili.com"},
            new String[]{"SESSDATA", "bili_jct", "DedeUserID"},
            "https://www.bilibili.com/"),

    /** 快手：live.kuaishou.com 与 www.kuaishou.com 共用 passport 登录态 */
    KuaiShou("KuaiShou", "Cookie.KuaiShou",
            new String[]{".kuaishou.com", "live.kuaishou.com", "www.kuaishou.com", "passport.kuaishou.com"},
            new String[]{"passToken", "kuaishou.live.web_st", "kuaishou.web.cp.api_st", "userId"},
            "https://live.kuaishou.com/");

    /** 保存文件前缀，对应 cookie/DouYin.cookie */
    private final String filePrefix;
    /** 配置项名，对应 xxxr.setting 里的键 */
    private final String configKey;
    /** 注入作用域，带点表示所有子域生效 */
    private final String[] domains;
    /** 登录态判定用到的 Cookie 名，命中任意一个就认为带登录信息 */
    private final String[] loginCookieNames;
    /** 登录首页 */
    private final String homeUrl;

    CookiePlatform(String filePrefix, String configKey, String[] domains, String[] loginCookieNames, String homeUrl) {
        this.filePrefix = filePrefix;
        this.configKey = configKey;
        this.domains = domains;
        this.loginCookieNames = loginCookieNames;
        this.homeUrl = homeUrl;
    }

    public String getFilePrefix() {
        return filePrefix;
    }

    public String getConfigKey() {
        return configKey;
    }

    public String[] getDomains() {
        return domains;
    }

    public String[] getLoginCookieNames() {
        return loginCookieNames;
    }

    public String getHomeUrl() {
        return homeUrl;
    }

    /**
     * 按名字找平台（大小写不敏感，兼容 KuaiShou / Kuaishou）
     */
    public static CookiePlatform of(String name) {
        if (StrUtil.isBlank(name)) {
            return null;
        }
        for (CookiePlatform platform : values()) {
            if (platform.name().equalsIgnoreCase(name) || platform.filePrefix.equalsIgnoreCase(name)) {
                return platform;
            }
        }
        return null;
    }

    /**
     * 从浏览器上下文 key（如 {@code DouYin-123456}）反推平台
     */
    public static CookiePlatform ofKey(String key) {
        if (StrUtil.isBlank(key)) {
            return null;
        }
        int idx = key.indexOf('-');
        return of(idx > 0 ? key.substring(0, idx) : key);
    }

    /**
     * Cookie 串里是否还有登录标记（用于判断能不能把页面上的 Cookie 回写覆盖旧值）
     */
    public boolean hasLoginMark(String cookieStr) {
        if (StrUtil.isBlank(cookieStr)) {
            return false;
        }
        for (String name : loginCookieNames) {
            if (cookieStr.contains(name + "=")) {
                return true;
            }
        }
        return false;
    }
}
