package cn.zhangheng.browser.header;

import cn.zhangheng.common.util.UserAgentUtil;
import com.microsoft.playwright.Browser;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 一份「浏览器身份」的完整请求头：UA、Client Hints（sec-ch-ua 系列）、语言、视口、时区。
 * <p>
 * 为什么要有这个类：抖音这类站点的风控 token（ttwid、msToken、s_v_web_id…）是在某个浏览器指纹下签发的，
 * UA 是其中权重最高的一项。以前各个链路各自随机取 UA —— 上下文建上下文时取一个、接口请求时又取一个、
 * ws 抓包再取一个 —— 于是同一份 Cookie 会被塞进不同 UA 的请求里，表现为 token 频繁失效、验证码变多。
 * 现在整条链路只认这一个对象：由 UA 推导出 platform / sec-ch-ua / 视口，上下文、接口请求用它，
 * 落盘也只落 UA，重启后还是同一张脸。
 *
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/12/11 星期五
 * @version: 1.0
 * @description: 统一的浏览器身份请求头
 */
public final class BrowserHeader {

    private static final Pattern CHROME_VER = Pattern.compile("Chrome/(\\d+)");
    private static final Pattern EDGE_VER = Pattern.compile("Edg/(\\d+)");
    public static final String ACCEPT_LANGUAGE = "zh-CN,zh;q=0.9";
    public static final String LOCALE = "zh-CN";
    public static final String TIMEZONE = "Asia/Shanghai";
    public static final String ACCEPT = "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8";

    private final String userAgent;
    private final String platform;
    private final String secChUa;
    private final int majorVersion;
    private final int width;
    private final int height;

    private BrowserHeader(String userAgent) {
        this.userAgent = userAgent.trim();
        Matcher edgeMatcher = EDGE_VER.matcher(this.userAgent);
        boolean edge = edgeMatcher.find();
        Matcher chromeMatcher = CHROME_VER.matcher(this.userAgent);
        this.majorVersion = chromeMatcher.find() ? parseVersion(chromeMatcher.group(1))
                : (edge ? parseVersion(edgeMatcher.group(1)) : 140);
        boolean mac = this.userAgent.contains("Macintosh");
        this.platform = mac ? "macOS" : "Windows";
        String brand = edge ? "Microsoft Edge" : "Google Chrome";
        this.secChUa = "\"Chromium\";v=\"" + majorVersion + "\", \"Not-A.Brand\";v=\"99\", \"" + brand + "\";v=\"" + majorVersion + "\"";
        // 视口由 UA 决定同一个值：同一张脸每次重建上下文分辨率都不变，别让视口在指纹里来回跳。
        // macOS 的 UA 不能配 1366x768 这类 Windows 笔记本分辨率，否则分辨率和平台对不上。
        int[] viewport = mac ? macViewport(this.userAgent) : UserAgentUtil.PC_VIEWPORTS[Math.abs(this.userAgent.hashCode()) % UserAgentUtil.PC_VIEWPORTS.length];
        this.width = viewport[0];
        this.height = viewport[1];
    }

    /** macOS 常见逻辑分辨率（Retina 缩放后的等效尺寸） */
    private static final int[][] MAC_VIEWPORTS = {{1440, 900}, {1728, 1080}, {1920, 1080}, {1680, 1050}};

    private static int[] macViewport(String userAgent) {
        return MAC_VIEWPORTS[Math.abs(userAgent.hashCode()) % MAC_VIEWPORTS.length];
    }

    /** 由 UA 推导出完整的身份头；同一 UA 永远得到同一份结果 */
    public static BrowserHeader of(String userAgent) {
        if (userAgent == null || userAgent.trim().isEmpty()) {
            return random();
        }
        return new BrowserHeader(userAgent);
    }

    /** 从浏览器 UA 池里随机取一张脸（只应在「这个 key 还没有身份」时调用） */
    public static BrowserHeader random() {
        return new BrowserHeader(UserAgentUtil.getRandomPc());
    }

    private static int parseVersion(String ver) {
        try {
            return Integer.parseInt(ver);
        } catch (NumberFormatException e) {
            return 140;
        }
    }

    public String getUserAgent() {
        return userAgent;
    }

    public String getPlatform() {
        return platform;
    }

    public String getSecChUa() {
        return secChUa;
    }

    public int getMajorVersion() {
        return majorVersion;
    }

    public int getWidth() {
        return width;
    }

    public int getHeight() {
        return height;
    }

    /**
     * Client Hints + 语言：浏览器请求和接口请求共用这一套
     */
    public Map<String, String> clientHints() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept-Language", ACCEPT_LANGUAGE);
        headers.put("sec-ch-ua", secChUa);
        headers.put("sec-ch-ua-mobile", "?0");
        headers.put("sec-ch-ua-platform", "\"" + platform + "\"");
        return headers;
    }

    /**
     * 接口请求用的完整头（不含 Cookie，Cookie 由调用方按账号/游客分别注入）
     */
    public Map<String, String> requestHeaders() {
        Map<String, String> headers = clientHints();
        headers.put("User-Agent", userAgent);
        headers.put("Accept", ACCEPT);
        return headers;
    }

    /**
     * 把这份身份应用到 Playwright 上下文：UA、视口、语言、时区、Client Hints 一次性对齐
     */
    public void applyTo(Browser.NewContextOptions options) {
        if (options == null) {
            return;
        }
        options.setUserAgent(userAgent);
        options.setViewportSize(width, height);
        options.setLocale(LOCALE);
        options.setTimezoneId(TIMEZONE);
        options.setExtraHTTPHeaders(clientHints());
    }

    @Override
    public String toString() {
        return platform + "/" + majorVersion + " " + width + "x" + height;
    }
}
