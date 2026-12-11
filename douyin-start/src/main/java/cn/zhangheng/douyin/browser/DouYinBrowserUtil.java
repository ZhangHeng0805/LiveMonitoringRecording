package cn.zhangheng.douyin.browser;

import cn.hutool.core.util.StrUtil;
import cn.zhangheng.browser.bean.BrowserAPI;
import cn.zhangheng.browser.cookie.CookieJar;
import cn.zhangheng.browser.cookie.CookiePlatform;
import cn.zhangheng.browser.factory.MyBrowser;
import cn.zhangheng.browser.factory.PlaywrightBrowserFactory;
import cn.zhangheng.browser.header.BrowserHeader;
import cn.zhangheng.browser.header.BrowserHeaderStore;
import cn.zhangheng.browser.util.BrowserUtil;
import cn.zhangheng.douyin.bean.DouYinRoom;
import cn.zhangheng.record.WebSocketModel;
import cn.zhangheng.record.bean.RoomSetting;
import cn.zhangheng.record.health.RiskControlMonitor;
import com.microsoft.playwright.*;
import com.microsoft.playwright.options.LoadState;
import com.zhangheng.util.RandomUtil;
import lombok.extern.slf4j.Slf4j;

import java.net.MalformedURLException;
import java.net.URL;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static cn.zhangheng.douyin.browser.DouYinBrowserUtil.TARGET_REQUEST_PREFIX;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/11/07 星期六 10:21
 * @version: 1.0
 * @description:
 */
@Slf4j
public class DouYinBrowserUtil {
    public static final Pattern STATUS_STR_PATTERN = Pattern.compile("\\\\\"status_str\\\\\":\\\\\"([^\"]+)\\\\\"");
    public static final Pattern NICKNAME_PATTERN = Pattern.compile("\\\\\"nickname\\\\\":\\\\\"([^\"]+)\\\\\"");
    /**
     * 头像地址：从 avatar_thumb 之后找到第一个 http(s) 地址并截到引号/反斜杠/逗号为止。
     * 页面里 cover、房间封面等多个对象都带 url_list，只取页面第一个 url_list 会抓到别的图，
     * 甚至抓到字面量 "url_list" 这种脏值，因此必须锚定 avatar_thumb 且做 URL 校验。
     */
    public static final int AVATAR_SEARCH_WINDOW = 600;
    public static final String TARGET_REQUEST_PREFIX = "https://live.douyin.com/webcast/room/web/enter/";
    public static final String TARGET_WSS = ".douyin.com/webcast/im/push/v2/";
    /**
     * 页面已经抓到的弹幕 wss 缓存时间：数据刷新和弹幕启动通常只间隔几秒，
     * 这个缓存可以省掉弹幕线程再完整加载一次直播页。
     */
    public static final long WEBCAST_WSS_CACHE_MS = 5 * 60_000L;

    /**
     * Cookie 是否带<b>真正的账号登录态</b>。
     * <p>
     * 不能直接用 {@code CookiePlatform.hasLoginMark}：抖音的 ttwid 也算登录标记（回写时需要它），
     * 但只有 ttwid 的游客 Cookie 同样会命中，那样会把游客误判成登录态。
     * 这里按账号键（sessionid / sessionid_ss / sid_tt）判断。
     */
    public static boolean isLoginCookie(String cookie) {
        return CookiePlatform.DouYin.accountId(cookie) != null;
    }

    /**
     * 游客上下文的 key 前缀。
     * <p>
     * 故意不写成 {@code DouYin-guest-xxx}：{@code CookiePlatform.ofKey} 只取第一个 '-' 之前的部分，
     * 那样仍会被当成抖音、仍然注入登录 Cookie。用独立前缀让工厂/回写环节直接认不出来，
     * 这个上下文就永远是干净的游客态。
     */
    public static final String GUEST_KEY_PREFIX = "GuestDouYin-";

    /** 直播数据刷新 / 游客弹幕用的浏览器上下文 key：每个房间一份，互不共享设备指纹 */
    public static String guestKey(DouYinRoom room) {
        return GUEST_KEY_PREFIX + room.getRoomKey();
    }

    /**
     * 游客上下文被拿去抓了多少次页面（按房间 key 计数）。
     * 一张游客脸一直用下去，请求密度都压在同一个 ttwid/设备指纹上，容易被抖音判定成机器；
     * 用满上限就重建上下文换一张新的脸，把请求摊薄到多个游客身份上。
     */
    private static final Map<String, java.util.concurrent.atomic.AtomicInteger> GUEST_USES = new java.util.concurrent.ConcurrentHashMap<>();
    /** 配置缺失时的默认轮换次数 */
    public static final int DEFAULT_GUEST_ROTATE_TIMES = 30;

    /**
     * 记一次游客上下文使用，并判断这次要不要换新游客。
     * <p>
     * 只在真正「用游客上下文抓页面」的地方调用（数据刷新页），弹幕复用缓存/连已有 ws 不计次。
     *
     * @return true 表示这张游客脸用满了，本次应当重建上下文换个新游客
     */
    public static boolean useGuestOnce(DouYinRoom room) {
        if (room == null) {
            return false;
        }
        int limit = guestRotateTimes(room);
        if (limit <= 0) {
            return false;
        }
        String key = guestKey(room);
        java.util.concurrent.atomic.AtomicInteger counter = GUEST_USES.computeIfAbsent(key,
                k -> new java.util.concurrent.atomic.AtomicInteger());
        int used = counter.incrementAndGet();
        if (used < limit) {
            return false;
        }
        // 用满了：计数归零，并丢掉房间缓存的游客 Cookie，避免弹幕重连时又拿旧脸去连
        counter.set(0);
        room.setGuestCookie(null);
        // 真正换脸：只清 Cookie 不够，上下文的 UA/Client Hints/视口也得换，
        // 否则新建出来的还是同一张脸，换 Cookie 等于白换
        BrowserHeader fresh = BrowserHeaderStore.rotate(key);
        log.info("直播间[{}]游客身份已使用{}次，换一张新的游客脸：{}", room.getId(), used, fresh);
        return true;
    }

    /** 游客轮换上限：0 或负数表示不轮换 */
    public static int guestRotateTimes(DouYinRoom room) {
        try {
            RoomSetting setting = room == null ? null : room.getSetting();
            if (setting == null || setting.getDouyinGuestRotateTimes() <= 0) {
                return 0;
            }
            return setting.getDouyinGuestRotateTimes();
        } catch (Throwable e) {
            return DEFAULT_GUEST_ROTATE_TIMES;
        }
    }

    /**
     * 弹幕直连用的账号态上下文 key：按账号分，同账号所有房间共用一个。
     * 账号由 {@link DouYinAccountPool} 租给唯一一个直播间，所以这个上下文同一时刻只会有一个房间在打开。
     */
    public static String loginWsKey(DouYinRoom room) {
        if (room == null) {
            return "DouYin-ws-default";
        }
        String account = room.getAccountId();
        if (StrUtil.isBlank(account)) {
            account = CookiePlatform.DouYin.accountId(room.getLeasedCookie());
        }
        return "DouYin-ws-" + (StrUtil.isNotBlank(account) ? account : "default");
    }

    /**
     * 账号页兜底抓流用的上下文 key：和弹幕 ws 的上下文分开，
     * 避免一次兜底导航和正在进行的 ws 捕获抢同一个页面。
     */
    public static String accountDataKey(DouYinRoom room) {
        return loginWsKey(room).replace("DouYin-ws-", "DouYin-data-");
    }

    /**
     * 注入 Cookie。
     * <p>
     * 老逻辑是「上下文有 Cookie 就直接 return」，导致一份 Cookie 被钉死在一个直播间上下文里，
     * 页面轮换出的新 ttwid/msToken 永远出不去，换直播间就失效。现在统一走 {@link CookieJar}：
     * 传了 Cookie 就注这份（账号租约里的 Cookie 优先，回写时按池合并），
     * 传 null 表示游客页（直播数据刷新）：不注入任何登录态。
     *
     * @param cookieOverride 要注入的账号 Cookie；null/空 = 游客，不注入
     */
    public static void setRoomCookie(DouYinRoom room, MyBrowser myBrowser, String cookieOverride) {
        if (StrUtil.isBlank(cookieOverride)) {
            return;
        }
        String target = cookieOverride.trim();
        try {
            // 和平台池里那份一致时按池处理，才允许把页面轮换出的新值回写
            String jarCookie = CookieJar.get(CookiePlatform.DouYin);
            String override = target.equals(jarCookie) ? null : target;
            String current = myBrowser.getContent().getCookie();
            // 工厂建上下文时会先注入池里的主 Cookie（可能是另一个账号）。指定了别的账号时
            // 必须强制覆盖，否则 applyTo 会认为「本上下文已指定 Cookie」而直接跳过，弹幕就连错号。
            String currentAccount = CookiePlatform.DouYin.accountId(current);
            String targetAccount = CookiePlatform.DouYin.accountId(target);
            boolean force = StrUtil.isNotBlank(current) && !target.equals(current)
                    && (currentAccount == null || !currentAccount.equals(targetAccount));
            CookieJar.applyTo(myBrowser.getContent(), CookiePlatform.DouYin, override, force);
        } catch (Exception e) {
            log.warn("注入抖音 Cookie 失败，继续无 Cookie 解析：{}", e.getMessage());
        }
    }

    public static boolean extractLivingStatus(String pageSource) {
        String status = extractStr(pageSource, STATUS_STR_PATTERN, null);
        return "2".equals(status);
    }

    /**
     * 把页面里已经建立的弹幕 WebSocket 固化成可直连的模型。
     * Cookie 必须在页面导航完成后取，避免拿到半初始化的上下文 Cookie。
     */
    public static WebSocketModel buildWebcastWss(MyBrowser browser, Page page, WebSocket webSocket) {
        if (browser == null || page == null || webSocket == null) {
            return null;
        }
        try {
            String url = webSocket.url();
            if (StrUtil.isBlank(url) || !url.contains(TARGET_WSS)) {
                return null;
            }
            String userAgent = browser.getContent().getUserAgent();
            String cookie = BrowserUtil.toCookieStr(page.context().cookies());
            if (StrUtil.isBlank(userAgent) || StrUtil.isBlank(cookie)) {
                return null;
            }
            WebSocketModel model = new WebSocketModel();
            model.setUrl(url);
            model.setUserAgent(userAgent);
            model.setCookie(cookie);
            return model;
        } catch (Exception e) {
            log.debug("提取弹幕 wss 失败：{}", e.getMessage());
            return null;
        }
    }

    public static void cacheWebcastWss(DouYinRoom room, MyBrowser browser, Page page, WebSocket webSocket) {
        WebSocketModel model = buildWebcastWss(browser, page, webSocket);
        if (model == null || !model.isUse()) {
            return;
        }
        room.setWebcastWss(model);
        room.setWebcastWssTime(System.currentTimeMillis());
        log.debug("{} 已缓存弹幕 wss，后续启动弹幕可直接复用", room.getId());
    }

    /**
     * 取数据刷新阶段缓存的 wss；超过缓存时间或地址失效时返回 null，让调用方回退到页面捕获。
     */
    public static WebSocketModel getCachedWebcastWss(DouYinRoom room) {
        WebSocketModel model = room.getWebcastWss();
        if (model == null || !model.isUse()) {
            return null;
        }
        long cacheTime = room.getWebcastWssTime();
        if (cacheTime <= 0 || System.currentTimeMillis() - cacheTime > WEBCAST_WSS_CACHE_MS) {
            room.setWebcastWss(null);
            room.setWebcastWssTime(0);
            return null;
        }
        if (StrUtil.isBlank(model.getUrl()) || !model.getUrl().contains(TARGET_WSS)) {
            room.setWebcastWss(null);
            room.setWebcastWssTime(0);
            return null;
        }
        return model;
    }

    public static String extractNickname(String pageSource) {
        return extractStr(pageSource, NICKNAME_PATTERN,
                new HashSet<>(Collections.singletonList("$undefined")));
    }

    // 封装安全获取标题的方法（加重试）
    private static String safeGetTitle(Page page) {
        int retry = 5;
        while (retry > 0) {
            try {
                return page.title();
            } catch (Throwable e) {
                retry--;
                if (retry == 0) throw e;
                // 重试前等待上下文稳定
                page.waitForLoadState(LoadState.DOMCONTENTLOADED);
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ignored) {
                }
            }
        }
        return "";
    }


    /**
     * 通用正则提取方法（复用逻辑）
     *
     * @param content       原始字符串
     * @param excludeValues 需要排除的值集合（如{"", "0", "null"}）
     * @return 第一个不在排除集合中的值；若所有值都被排除，返回null
     */
    public static String extractStr(String content, Pattern pattern, Set<String> excludeValues) {
        // 参数校验：避免空指针
        if (content == null) {
            return null;
        }

        Matcher matcher = pattern.matcher(content);

        // 循环查找所有匹配项
        while (matcher.find()) {
            // 提取值并处理转义字符
            String value = matcher.group(1).trim();

            // 排除指定值
            if (excludeValues == null || !excludeValues.contains(value)) {
                return value; // 返回第一个有效匹配
            }
            // 若在排除集合中，继续查找下一个
        }

        // 所有匹配都被排除或无匹配
        return null;
    }

    /**
     * 提取直播间信息（独立方法，便于维护）
     */
    public static Boolean extractRoomInfo(DouYinRoom room, Page page) {
        String title = safeGetTitle(page);
        if (title == null) {
            title = "";
        }
        if (title.contains("验证码")) {
            log.warn("访问" + room.getRoomUrl() + "导致浏览器触发验证码验证机制！");
            RiskControlMonitor.record(room.getPlatform(), room.getRoomKey(),
                    RiskControlMonitor.Kind.CAPTCHA, "页面标题含验证码");
            return false;
        }
        String pageSource = page.content();
        return extractRoomInfo(room, pageSource);
    }

    /**
     * 从页面源码里提取头像链接：定位 avatar_thumb，再取其后第一个 http(s) 地址。
     * 注意页面里是 JSON 转义后的文本（形如 \"avatar_thumb\":{\"url_list\":[\"https://...\"），
     * 所以遇到 \" 就是地址结束；另外 douyin 偶尔把斜杠转义成 \/，这里顺手还原。
     */
    public static String extractAvatarUrl(String pageSource) {
        if (StrUtil.isBlank(pageSource)) {
            return null;
        }
        int anchor = pageSource.indexOf("avatar_thumb");
        if (anchor < 0) {
            return null;
        }
        int start = pageSource.indexOf("http", anchor);
        if (start < 0 || start - anchor > AVATAR_SEARCH_WINDOW) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        int i = start;
        while (i < pageSource.length()) {
            char c = pageSource.charAt(i);
            if (c == '\\') {
                // \/ 是转义斜杠，还原后继续；其它转义（\" 结束、\u0026 参数）直接截断
                if (i + 1 < pageSource.length() && pageSource.charAt(i + 1) == '/') {
                    sb.append('/');
                    i += 2;
                    continue;
                }
                break;
            }
            if (c == '"' || c == '\'' || c == ']' || c == '}' || c == ',' || Character.isWhitespace(c)) {
                break;
            }
            sb.append(c);
            i++;
        }
        return sb.length() > 0 ? sb.toString() : null;
    }

    /**
     * 校验并清洗头像地址：
     * 1) 去掉转义残留（尾部反斜杠、转义斜杠）；
     * 2) 含 unicode 转义时先反转义；
     * 3) 只接受 http(s) 开头且有主机的地址，其余一律视为无效（例如误抓到的 "url_list"）。
     */
    public static String normalizeAvatar(String raw) {
        if (StrUtil.isBlank(raw)) {
            return null;
        }
        String v = raw.trim().replace("\\/", "/");
        // 正则/字符串截取常把 JSON 转义尾部的反斜杠带进来（形如 xxx.jpeg?from=3067671334\），
        // 这种地址浏览器请求必 404，直接在第一个反斜杠处截断
        int firstBackslash = v.indexOf('\\');
        if (firstBackslash >= 0) {
            v = v.substring(0, firstBackslash).trim();
        }
        if (!(v.startsWith("http://") || v.startsWith("https://")) || !v.contains(".")) {
            return null;
        }
        return v;
    }

    public static Boolean extractRoomInfo(DouYinRoom room, String pageSource) {
        if (pageSource == null) {
            log.warn("页面源码为空，无法提取房间信息");
            return false;
        }
        int index = pageSource.lastIndexOf("\\\"roomStore\\\":");
        if (index > 0) {
            pageSource = pageSource.substring(index);
        } else {
            if (pageSource.indexOf("<title>验证码") > 0) {
                log.warn("API触发验证码验证机制！");
                RiskControlMonitor.record(room.getPlatform(), room.getRoomKey(),
                        RiskControlMonitor.Kind.CAPTCHA, "接口/页面源码含验证码");
                return null;
            }
            log.warn("pageSource未获取到有效内容");
            RiskControlMonitor.record(room.getPlatform(), room.getRoomKey(),
                    RiskControlMonitor.Kind.EMPTY_BODY, "页面未获取到有效内容");
            return null;
        }
        // 正则提取直播状态
        room.setLiving(extractLivingStatus(pageSource));

        // 正则提取昵称（避免重复提取）
        if (room.getNickname() == null) {
            String nickname = extractNickname(pageSource);
            room.setNickname(nickname);
        }
        // 已有头像若是脏数据（例如历史误抓的 "url_list"），按空处理，让本轮重新抓一次
        if (normalizeAvatar(room.getAvatar()) == null) {
            room.setAvatar(null);
        }
        if (StrUtil.isBlank(room.getAvatar())) {
            String avatar = normalizeAvatar(extractAvatarUrl(pageSource));
            if (avatar != null) {
                room.setAvatar(avatar);
            } else {
                log.debug("{} 未抽取到有效头像地址，本轮跳过头像更新", room.getId());
            }
        }
        return true;
    }


    public static void getRequestApi(DouYinRoom room, Request request) {
        getRequestApi(room, request, TARGET_REQUEST_PREFIX);
    }

    public static void getRequestApi(DouYinRoom room, Request request, String TARGET_REQUEST_PREFIX) {
        if (request == null) return;
        String url = request.url();
        // 匹配目标GET请求
        if (url.startsWith(TARGET_REQUEST_PREFIX)) {
            BrowserAPI browserApi = room.getBrowserApi();
            if (browserApi==null){
                browserApi=new BrowserAPI(TARGET_REQUEST_PREFIX);
                room.setBrowserApi(browserApi);
            }
            Map<String, String> headers = request.allHeaders();
            browserApi.setDataUrl(url);
            browserApi.setHeaders(headers);
            if (room.isLiving())
                log.debug(room.getId() + "-直播状态: 已开启\n===== 监听URL: {}\n===== 请求头: {}",
                        browserApi.getDataUrl(), browserApi.getHeaders());
        }
    }

    public static void getResponseApi(DouYinRoom room, Response response) {
        String url = response.url();
        if (url.startsWith(TARGET_REQUEST_PREFIX)) {
            BrowserAPI browserApi = room.getBrowserApi();
            browserApi.setDataUrl(url);
            browserApi.setResponseBody(response.text());
        }
    }

    public static void navigateAfterHandle(MyBrowser browser) {
        Page page = browser.getPage();
        String title = page.title();
        if (!title.contains("验证码")) {
            if (!PlaywrightBrowserFactory.isHeadless()) {
                int count = browser.getContent().getPageCount();
                if (count % 10 == 0) {
                    PlaywrightBrowserFactory.setHeadless(true);
                    PlaywrightBrowserFactory.closeBrowser();
                }
            }
        } else {
            //为了应对手动验证码
            if (PlaywrightBrowserFactory.isHeadless()) {
                PlaywrightBrowserFactory.setHeadless(false);
                PlaywrightBrowserFactory.closeBrowser();
            } else {
                page.waitForFunction("keyword => document.title.includes(keyword)",
                        "抖音直播间",
                        new Page.WaitForFunctionOptions().setTimeout(15000));
            }
        }
    }

    public static String getDouyinFingerprintScript() {
        String initScript =
                "Object.defineProperty(navigator, 'webdriver', { get: () => undefined });\n" +
                        "if (!window.chrome) {\n" +
                        "  window.chrome = {\n" +
                        "    runtime: {},\n" +
                        "    webstore: {}\n" +
                        "  };\n" +
                        "}\n" +
                        "Object.defineProperty(navigator, 'plugins', {\n" +
                        "  get: () => [\n" +
                        "    { name: 'Chrome PDF Plugin', filename: 'internal-pdf-viewer', description: '' },\n" +
                        "    { name: 'Widevine Content Decryption Module', filename: 'widevinecdm.dll', description: '' }\n" +
                        "  ]\n" +
                        "});\n" +
                        "Object.defineProperty(navigator, 'mimeTypes', {\n" +
                        "  get: () => [\n" +
                        "    { type: 'application/pdf', suffixes: 'pdf', description: '' }\n" +
                        "  ]\n" +
                        "});\n" +
                        "Object.defineProperty(navigator, 'languages', { get: () => ['zh‑CN', 'zh', 'en'] });\n";
        // java层随机硬件参数
        int mem = new int[]{4, 8, 16}[RandomUtil.randomInt(3)];
        int cpuCore = new int[]{4, 6, 8, 12}[RandomUtil.randomInt(4)];

        String script = initScript + String.format("Object.defineProperty(navigator, 'deviceMemory', { get: () => %d });\n" +
                "Object.defineProperty(navigator, 'hardwareConcurrency', { get: () => %d });", mem, cpuCore);
        return script;
    }

    /**
     * 一键构建抖音PC网页Context配置：UA、分辨率、语言、时区、Client Hints 全部由 {@link BrowserHeader} 推导，
     * 同一个 UA 永远得到同一套身份，不会出现「UA 变了但 sec-ch-ua 还是旧版本」这种自相矛盾的指纹。
     */
    public static Browser.NewContextOptions buildDouyinPcContextOptions(String ua) {
        Browser.NewContextOptions options = new Browser.NewContextOptions();
        BrowserHeader.of(ua).applyTo(options);
        return options;
    }
}
