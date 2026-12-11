package cn.zhangheng.douyin.browser;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONConfig;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import cn.zhangheng.browser.bean.BrowserAPI;
import cn.zhangheng.browser.cookie.CookieJar;
import cn.zhangheng.browser.cookie.CookiePlatform;
import cn.zhangheng.browser.exception.PlaywrightExceptionParser;
import cn.zhangheng.browser.factory.MyBrowser;
import cn.zhangheng.browser.factory.PlaywrightBrowserFactory;
import cn.zhangheng.browser.util.BrowserUtil;
import cn.zhangheng.common.cache.CacheWithOnceLoadHelper;
import cn.zhangheng.common.setting.ConfigKit;
import cn.zhangheng.douyin.bean.work.DouYinWork;
import cn.zhangheng.douyin.bean.work.DouYinWorkCounter;
import cn.zhangheng.douyin.util.DouYinUtil;
import cn.zhangheng.record.bean.Setting;
import cn.zhangheng.record.bean.work.Author;
import cn.zhangheng.record.bean.work.Work;
import cn.zhangheng.record.okhttp.OkHttpShortLinkUtil;
import com.microsoft.playwright.*;
import com.microsoft.playwright.options.WaitUntilState;
import com.zhangheng.util.TimeUtil;
import lombok.extern.slf4j.Slf4j;

import java.util.*;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/10/23 星期四 12:44
 * @version: 1.0
 * @description:
 */
@Slf4j
public class DouYinVideoParse {

    private static final String urlVideoPrefix = "https://www.douyin.com/aweme/v1/web/aweme/detail/";
    private static final String urlImagePrefix = "https://www.douyin.com/aweme/v1/web/mix/aweme/";
    private static final String urlImagePrefix2 = "https://www.douyin.com/aweme/v1/web/aweme/post/";

    /**
     * 作品 ID 提取：分享短链最终会落到 /video/{id} 或 /note/{id}
     */
    private static final java.util.regex.Pattern AWEME_ID_PATTERN =
            java.util.regex.Pattern.compile("(?:video|note)/(\\d+)");
    /**
     * 签名页上下文单独使用一个 key，避免复用作品页解析的 Page。
     * 这个 Page 只加载一次抖音首页，用来调用 byted_acrawler.frontierSign 生成 X-Bogus。
     */
    private static final String SIGNER_BROWSER_KEY = DouYinVideoParse.class.getName() + "#api-signer";
    private static final Object SIGNER_LOCK = new Object();
    private static volatile Page signerPage;

    /**
     * 抖音详情接口的请求脚本。frontierSign 生成签名后直接用页面同源 fetch，
     * 这样能带上浏览器里的 Cookie / uifid 等风控参数，不再打开作品页等待接口响应。
     */
    private static final String API_FETCH_SCRIPT =
            "(u) => {\n" +
            "  try {\n" +
            "    const s = window.byted_acrawler.frontierSign({ url: u });\n" +
            "    const b = s && (s['X-Bogus'] || s['a_bogus']);\n" +
            "    if (!b) return JSON.stringify({ error: '签名生成失败' });\n" +
            "    const key = s['X-Bogus'] ? 'X-Bogus' : 'a_bogus';\n" +
            "    const full = u + '&' + key + '=' + encodeURIComponent(b);\n" +
            "    return fetch(full, { credentials: 'include', headers: { 'Referer': 'https://www.douyin.com/' } })\n" +
            "      .then(async r => JSON.stringify({ status: r.status, body: await r.text() }));\n" +
            "  } catch (e) { return JSON.stringify({ error: String(e) }); }\n" +
            "}";

    private static final CacheWithOnceLoadHelper<String, DouYinWork> queryHelper;

    static {
        queryHelper = CacheWithOnceLoadHelper.<String, DouYinWork>builder(DouYinVideoParse::parse)
                .cacheExpireMs(10 * 60_000)
                .loadTimeoutMs(60_000)
                .cacheMaxSize(10)
                .retrySleepMs(1000)
                .maxRetry(0)
                .pool(2, 10, 20)
                .holderMapMaxSize(10)
                .failCoolDownMs(1000)
                .build();
    }

    public static void main(String[] args) throws Exception {
        String s = "5.87 复制打开抖音，看看【兰小美的作品】真的可以Kiss的吗？# 感觉至上  https://v.douyin.com/DmvoYc86eQc/ :6pm Iip:/ 01/04 a@n.qr ";
//        String s = "0.28 Z@z.Ty :1pm 03/22 xsR:/ 那个……可以认识一下吗# 感觉至上 # 男生  https://v.douyin.com/HFnMsnbv_yI/ 复制此链接，打开Dou音搜索，直接观看视频！";
//        String s = "5.87 素衫自有凌云气 锐目全无畏世心   https://v.douyin.com/ksjaDSGgWrg/ 复制此链接，打开抖音搜索，直接观看视频！ M@W.mQ :0pm dAg:/ 03/12 ";
//        String s = "6.12 复制打开抖音，看看【总掉萌萌泪的图文作品】便利店后面吸烟的两人。# 短发 # 日系 # 社畜... https://v.douyin.com/gi6Twv6Zb60/ H@v.FH 06/10 Rxs:/ :7pm ";
//        String s = "3.33 复制打开抖音，看看【吃不胖鸭丫的图文作品】旅行者，樱花瓣落得轻，风里裹着甜香～——我刚理完璃... https://v.douyin.com/T_5owcnkwak/ 10/27 BTL:/ q@R.KW ";
//        String s = "7.64 kCU:/ 09/28 i@p.QK 一起来看日出吧@小兰花 # 小兰花 # 看日出 # 直播截图  https://v.douyin.com/sX4ZhOA7M3Q/ 复制此链接，打开Dou音搜索，直接观看视频！";
//        String s = "8.43 j@P.xf 12/24 trr:/ 这个运镜好好玩，大家也可以试试# 感觉至上  https://v.douyin.com/BgpRfDDUeyw/ 复制此链接，打开Dou音搜索，直接观看视频！";
//        Setting setting = Setting.getInstance();
//        setting.setBrowserHeadless(false);
        long sta = System.currentTimeMillis();
        String link = DouYinUtil.extractDouyinLink(s);
        System.out.println(link);
        String finalUrl = DouYinUtil.getFinalUrl(link);
        System.out.println(finalUrl);
        System.out.println(DouYinUtil.extractNoteId(finalUrl));
        System.out.println(JSONUtil.parseObj(
                parse(s, false)).toStringPretty());
//        queryHelper.destroy();
        System.out.println("耗时:" + (System.currentTimeMillis() - sta));
    }

    public static DouYinWork parse(String shareUrl, boolean isRefresh) throws Exception {
        String link = DouYinUtil.extractDouyinLink(shareUrl);
        if (link == null) {
            throw new IllegalArgumentException("未识别到有效的抖音作品链接，请粘贴完整分享内容（含 v.douyin.com 短链）");
        }
        String key;
        try {
            String finalUrl = OkHttpShortLinkUtil.resolveShortUrl(link);
            key = finalUrl.substring(0, finalUrl.indexOf("/?"));
        } catch (Exception e) {
            key = link;
        }
        if (isRefresh) queryHelper.invalidate(key);
        long sta = System.currentTimeMillis();
        try {
            DouYinWork work = queryHelper.get(key, 120_000);
            log.info("抖音作品解析完成 key={} 刷新={} 耗时={}ms", key, isRefresh, System.currentTimeMillis() - sta);
            return work;
        } catch (Exception e) {
            log.warn("抖音作品解析失败 key={} 耗时={}ms 原因={}", key, System.currentTimeMillis() - sta, e.getMessage());
            throw e;
        }
    }

    public static DouYinWork parse(String shareUrl) {
        String link = DouYinUtil.extractDouyinLink(shareUrl);
        if (link == null) {
            throw new IllegalArgumentException("未识别到有效的抖音作品链接，请粘贴完整分享内容（含 v.douyin.com 短链）");
        }
        long sta = System.currentTimeMillis();
        try {
            // 缓存 key 本身可能就是最终的 /video/{id} 或 /note/{id}，这时不再多打一次短链
            String finalUrl = link;
            String awemeId = extractAwemeId(finalUrl);
            if (StrUtil.isBlank(awemeId)) {
                finalUrl = OkHttpShortLinkUtil.resolveShortUrl(link);
                awemeId = extractAwemeId(finalUrl);
            }
            if (StrUtil.isBlank(awemeId)) {
                throw new IllegalArgumentException("未能从作品链接中识别作品 ID：" + finalUrl);
            }
            DouYinWork work = parseByApi(awemeId);
            log.info("抖音作品 API 解析完成 awemeId={} 耗时={}ms", awemeId, System.currentTimeMillis() - sta);
            return work;
        } catch (Exception apiError) {
            // API 签名页初始化失败/接口风控时，保留原来的作品页兜底，避免整个功能不可用
            log.warn("抖音作品 API 解析失败，回退页面解析：{}", apiError.getMessage());
            return parseByPage(shareUrl);
        }
    }

    /**
     * 通过详情接口解析。签名由抖音首页里的 byted_acrawler.frontierSign 生成，
     * 数据请求完全走 /aweme/v1/web/aweme/detail/，不再打开作品页。
     */
    private static DouYinWork parseByApi(String awemeId) {
        Page page = getSignerPage();
        String apiUrl = buildDetailUrl(awemeId);
        Object result;
        synchronized (SIGNER_LOCK) {
            result = page.evaluate(API_FETCH_SCRIPT, apiUrl);
        }
        if (result == null) {
            throw new IllegalStateException("抖音详情接口没有返回内容");
        }
        JSONObject response = JSONUtil.parseObj(String.valueOf(result));
        String error = response.getStr("error");
        if (StrUtil.isNotBlank(error)) {
            throw new IllegalStateException("抖音详情接口请求失败：" + error);
        }
        int status = response.getInt("status", 0);
        String body = response.getStr("body");
        if (status != 200) {
            throw new IllegalStateException("抖音详情接口返回 HTTP " + status + "，body=" + brief(body));
        }
        if (isBlankBody(body)) {
            throw new IllegalStateException("抖音详情接口返回空 body，可能触发了风控");
        }
        return handleDetailData(body);
    }

    /**
     * 复用同一个抖音首页 Page 做签名。Page 失效（浏览器每日重启/上下文过期）时自动重建。
     */
    private static Page getSignerPage() {
        Page page = signerPage;
        if (isSignerPageUsable(page)) return page;
        synchronized (SIGNER_LOCK) {
            page = signerPage;
            if (isSignerPageUsable(page)) return page;
            MyBrowser myBrowser = PlaywrightBrowserFactory.getBrowser(SIGNER_BROWSER_KEY, 600_000, false);
            applyDouyinCookie(myBrowser);
            Page newPage = myBrowser.newPage(DouYinBrowserUtil.getDouyinFingerprintScript());
            try {
                BrowserUtil.navigatePage("https://www.douyin.com/", newPage, WaitUntilState.DOMCONTENTLOADED);
                newPage.waitForFunction(
                        "() => !!(window.byted_acrawler && window.byted_acrawler.frontierSign)",
                        null,
                        new Page.WaitForFunctionOptions().setTimeout(10_000)
                );
            } catch (Exception e) {
                try {
                    myBrowser.closePage(newPage);
                } catch (Exception ignored) {
                }
                signerPage = null;
                throw new IllegalStateException("抖音签名页初始化失败：" + e.getMessage(), e);
            }
            signerPage = newPage;
            return newPage;
        }
    }

    private static boolean isSignerPageUsable(Page page) {
        if (page == null) return false;
        try {
            return !page.isClosed() && page.url().startsWith("https://www.douyin.com/");
        } catch (Exception e) {
            return false;
        }
    }

    private static String extractAwemeId(String finalUrl) {
        if (StrUtil.isBlank(finalUrl)) return null;
        java.util.regex.Matcher matcher = AWEME_ID_PATTERN.matcher(finalUrl);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static String buildDetailUrl(String awemeId) {
        return urlVideoPrefix + "?device_platform=webapp&aid=6383&channel=channel_pc_web&aweme_id=" + awemeId
                + "&request_source=600&origin_type=video_page&version_code=190500&version_name=19.5.0"
                + "&cookie_enabled=true&platform=PC&browser_language=zh-CN&browser_platform=Win32"
                + "&browser_name=Chrome&browser_version=120.0.0.0&browser_online=true&engine_name=Blink"
                + "&engine_version=120.0.0.0&os_name=Windows&os_version=10&device_memory=8"
                + "&downlink=9.1&effective_type=4g&round_trip_time=0";
    }

    /**
     * 原来的作品页解析逻辑，保留为 API 失败时的兜底。
     */
    private static DouYinWork parseByPage(String shareUrl) {
        String link = DouYinUtil.extractDouyinLink(shareUrl);
        if (link == null) {
            throw new IllegalArgumentException("未识别到有效的抖音作品链接，请粘贴完整分享内容（含 v.douyin.com 短链）");
        }
        BrowserAPI browserApi = new BrowserAPI(null);
        JSONObject htmlJson = null;
        boolean success = false;
        MyBrowser myBrowser = PlaywrightBrowserFactory.getBrowser(DouYinVideoParse.class.getName(), 300_000, false);
        Page page = null;
        Throwable lastError = null;
        try {
            page = myBrowser.newPage(DouYinBrowserUtil.getDouyinFingerprintScript());
            applyDouyinCookie(myBrowser);
            BrowserUtil.navigatePage(link, page, WaitUntilState.DOMCONTENTLOADED);
            htmlJson = extractHtmlJson(page.content());
            Response response;
            try {
                response = BrowserUtil.waitForTargetResponse(page, 10_000, urlVideoPrefix, urlImagePrefix, urlImagePrefix2);
            } catch (Exception e) {
                log.info("页面刷新，重新监听响应！");
                page.reload(new Page.ReloadOptions().setTimeout(10_000).setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                response = BrowserUtil.waitForTargetResponse(page, 15_000, urlVideoPrefix, urlImagePrefix, urlImagePrefix2);
            }
            String body = response.text();
            // 抖音在风控/未登录时会「200 但空 body」，这时不能当成功，否则只会报一句解析格式错误
            if (isBlankBody(body)) {
                log.warn("目标接口返回空 body（status={}，url={}），刷新页面重试一次", safeStatus(response), response.url());
                response = retryAfterReload(page);
                body = response == null ? null : response.text();
            }
            if (isBlankBody(body)) {
                throw new RuntimeException(emptyBodyReason(response));
            }
            browserApi.setDataUrl(response.url());
            browserApi.setHeaders(response.request().headers());
            browserApi.setResponseBody(body);
            success = true;
        } catch (PlaywrightException pe) {
            lastError = pe;
            log.error("获取抖音作品信息失败！{}", PlaywrightExceptionParser.parse(pe).toSimpleString());
        } catch (Exception e) {
            lastError = e;
            log.error("获取抖音作品信息失败！{}", e.getMessage());
        } finally {
            myBrowser.closePage(page);
        }
        if (success) {
            DouYinWork work;
            if (browserApi.getDataUrl().startsWith(urlVideoPrefix)) {
                work = handleVideoData(browserApi.getResponseBody());
            } else {
                work = handleImageData(browserApi.getResponseBody(), htmlJson);
            }
            return work;
        } else {
            // 把真实的底层原因挂到异常上，前端/接口层就能显示「为什么失败」而不是空消息
            String reason = lastError == null ? "" : ("：" + PlaywrightExceptionParser.parse(lastError).toSimpleString());
            throw new RuntimeException("未解析到作品信息" + reason, lastError);
        }
    }


    /**
     * 抖音作品页需要登录态才稳定返回详情，缺失 Cookie 时接口常见「200 + 空 body」。
     * <p>
     * 统一走 {@link CookieJar}：优先用平台 Cookie 池（登录脚本那份）；池里为空时把配置里的内联
     * Cookie 当作种子放进池里，这样页面轮换出的 ttwid/msToken 也能回写，下次解析直接用新的。
     */
    private static synchronized void applyDouyinCookie(MyBrowser myBrowser) {
        try {
            CookiePlatform platform = CookiePlatform.DouYin;
            if (StrUtil.isBlank(CookieJar.get(platform))) {
                Setting setting = ConfigKit.get(Setting.class);
                String configured = setting == null ? null : Setting.parseCookie(setting.getCookieDouYin());
                if (StrUtil.isNotBlank(configured)) {
                    // 只放内存，不落盘：配置里本来就是用户自己维护的那份
                    CookieJar.put(platform, configured, null, false);
                    log.debug("作品解析：已把配置中的抖音 Cookie 作为种子放入 Cookie 池");
                }
            }
            if (StrUtil.isBlank(CookieJar.get(platform))) {
                log.debug("未配置抖音 Cookie，作品解析以游客态进行，可能被风控");
                return;
            }
            CookieJar.applyTo(myBrowser.getContent(), platform, null);
        } catch (Exception e) {
            log.warn("注入抖音 Cookie 失败，继续无 Cookie 解析：{}", e.getMessage());
        }
    }

    private static boolean isBlankBody(String body) {
        return body == null || body.trim().isEmpty();
    }

    private static String safeStatus(Response response) {
        if (response == null) return "null";
        try {
            return String.valueOf(response.status());
        } catch (Exception e) {
            return "unknown";
        }
    }

    /**
     * 空 body 时刷新页面再等一次目标响应，拿不到就返回 null
     */
    private static Response retryAfterReload(Page page) {
        try {
            page.reload(new Page.ReloadOptions().setTimeout(15_000).setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            return BrowserUtil.waitForTargetResponse(page, 15_000, urlVideoPrefix, urlImagePrefix, urlImagePrefix2);
        } catch (Exception e) {
            log.warn("空 body 重试未捕获到响应：{}", e.getMessage());
            return null;
        }
    }

    private static String emptyBodyReason(Response response) {
        if (response == null) {
            return "视频详情接口返回内容为空（刷新重试后仍未捕获到响应），可能是作品已删除、链接失效或触发了抖音风控";
        }
        String status = safeStatus(response);
        return "视频详情接口返回内容为空（status=" + status + "，url=" + response.url()
                + "），可能是作品已删除、链接失效、Cookie 失效或触发了抖音风控";
    }

    public static JSONObject extractHtmlJson(String html) {
        String sub1 = html.substring(html.indexOf("{\\\"awemeId\\\":"));
        String sub2 = sub1.substring(0, sub1.indexOf("]\\n\"])</script>"));
        String sub3 = sub2.replace("\\\"", "\"")
                .replace("\\\\\"", "\\\"")
                .replace("\"$undefined\"", "null");
        JSONObject entries = JSONUtil.parseObj(sub3);
//        System.out.println(entries.toStringPretty());
        return entries;
    }

    private static DouYinWork handleImageData(JSONObject htmlJson) {
        DouYinWork work = new DouYinWork(Work.Type.Image);
        JSONObject aweme = htmlJson.getJSONObject("aweme");
        if (aweme == null) return work;
        if (aweme.getInt("statusCode") == 0) {
            JSONObject detail = aweme.getJSONObject("detail");
            work.setTitle(detail.getStr("desc"));
            work.setCreateTime(TimeUtil.toTime(detail.getLong("createTime") * 1000));
            JSONObject authorInfo = detail.getJSONObject("authorInfo");
            Author author = new Author();
            author.setNickname(authorInfo.getStr("nickname"));
            author.setAvatar(authorInfo.getStr("avatarUri"));
            author.setFollower_count(authorInfo.getInt("followerCount"));
            work.setAuthor(author);
            JSONObject stats = detail.getJSONObject("stats");
            DouYinWorkCounter counter = new DouYinWorkCounter();
            counter.setLike_count(stats.getLong("diggCount"));
            counter.setCollect_count(stats.getInt("collectCount"));
            counter.setComment_count(stats.getInt("commentCount"));
            counter.setRecommend_count(stats.getInt("recommendCount"));
            counter.setShare_count(stats.getInt("shareCount"));
            work.setCounter(counter);
            String audio = detail.getJSONObject("music").getJSONObject("playUrl").getJSONArray("urlList").getStr(0);
            work.setAudioUrl(audio);
            JSONArray imagesObj = detail.getJSONArray("images");
            List<DouYinWork.Image> images = new ArrayList<>();
            List<DouYinWork.Video> videos = new ArrayList<>();
            for (int i = 0; i < imagesObj.size(); i++) {
                JSONObject img = imagesObj.getJSONObject(i);
                DouYinWork.Image image = new DouYinWork.Image();
                image.setUrl(img.getJSONArray("urlList").getStr(0));
                image.setSpecifications(img.getInt("width"), img.getInt("height"));
                images.add(image);
                JSONObject vid = img.getJSONObject("video");
                if (vid != null) {
                    DouYinWork.Video video = new DouYinWork.Video();
                    video.setUrl(vid.getStr("playApi"));
                    video.setSize(vid.getLong("dataSize"));
                    video.setSpecifications(vid.getInt("width"), vid.getInt("height"));
                    video.setCover(vid.getStr("cover"));
                    videos.add(video);
                }
            }
            work.setImages(images);
            if (!videos.isEmpty()) {
                work.setVideos(videos);
            }
        }
        return work;
    }

    /**
     * 判断接口返回体是否可用，返回 null 表示可用，否则返回人类可读的失败原因。
     * 用于把「空响应/风控页/非 JSON」和「JSON 结构变了」区分开，避免只报一句空的「解析格式错误：」。
     */
    private static String checkBody(String data, String apiName) {
        if (data == null || data.trim().isEmpty()) {
            return apiName + "返回内容为空，可能是作品已删除、链接失效或触发了抖音风控";
        }
        if (!JSONUtil.isTypeJSON(data)) {
            String preview = data.replaceAll("\\s+", " ").trim();
            if (preview.length() > 80) preview = preview.substring(0, 80) + "…";
            if (preview.contains("验证") || preview.contains("captcha") || preview.contains("滑块")) {
                return "触发抖音验证码/滑块校验，请稍后在页面点「刷新」重试";
            }
            return apiName + "返回的不是 JSON（长度 " + data.length() + "），开头为：" + preview;
        }
        return null;
    }

    /**
     * 截断错误上下文，避免把整段 JSON 塞进接口响应
     */
    private static String brief(String data) {
        if (data == null) return "null";
        String s = data.replaceAll("\\s+", " ").trim();
        return s.length() > 160 ? s.substring(0, 160) + "…" : s;
    }

    /**
     * 解析详情接口的 aweme_detail。视频和图集共用同一个接口，图集靠 images 字段区分。
     */
    private static DouYinWork handleDetailData(String data) {
        String bodyError = checkBody(data, "作品详情接口");
        if (bodyError != null) {
            throw new RuntimeException(bodyError);
        }
        JSONConfig jsonConfig = new JSONConfig();
        jsonConfig.setIgnoreError(true);
        JSONObject obj = JSONUtil.parseObj(data, jsonConfig);
        if (obj.getInt("status_code") != 0) {
            throw new RuntimeException("作品详情接口返回异常状态：" + obj.getStr("status_msg"));
        }
        JSONObject detail = obj.getJSONObject("aweme_detail");
        if (detail == null) {
            JSONObject filter = obj.getJSONObject("filter_detail");
            if (filter != null) {
                throw new RuntimeException(filter.getStr("notice") + "! " + filter.getStr("detail_msg"));
            }
            throw new RuntimeException("作品详情接口未返回 aweme_detail，可能是作品已删除或不可见");
        }
        JSONArray images = detail.getJSONArray("images");
        if (images != null && !images.isEmpty()) {
            return buildImageWork(detail);
        }
        return buildVideoWork(detail);
    }

    private static DouYinWork buildVideoWork(JSONObject detail) {
        DouYinWork video = new DouYinWork(Work.Type.Video);
        video.setTitle(titleOf(detail));
        video.setCreateTime(TimeUtil.toTime(new Date(detail.getLong("create_time") * 1000)));
        JSONObject author = detail.getJSONObject("author");
        if (author != null) video.parseAuthor(author);
        JSONObject statistics = detail.getJSONObject("statistics");
        if (statistics != null) video.parseCounter(statistics);
        JSONObject music = detail.getJSONObject("music");
        if (music != null) {
            video.setAudioUrl(firstUrl(music.getJSONObject("play_url"), "url_list"));
        }

        List<DouYinWork.Image> images = new ArrayList<>();
        JSONObject videoObj = detail.getJSONObject("video");
        if (videoObj != null) {
            JSONObject cover = videoObj.getJSONObject("cover");
            if (cover != null) {
                DouYinWork.Image image = new DouYinWork.Image();
                image.setUrl(firstUrl(cover, "url_list"));
                image.setSpecifications(cover.getInt("width", 0), cover.getInt("height", 0));
                images.add(image);
            }
            JSONObject dynamicCover = videoObj.getJSONObject("dynamic_cover");
            if (dynamicCover != null) {
                DouYinWork.Image image = new DouYinWork.Image();
                image.setUrl(firstUrl(dynamicCover, "url_list"));
                image.setSpecifications(dynamicCover.getInt("width", 0), dynamicCover.getInt("height", 0));
                images.add(image);
            }
        }
        if (!images.isEmpty()) video.setImages(images);

        List<DouYinWork.Video> videos = new ArrayList<>();
        if (videoObj != null) {
            JSONObject playAddr = videoObj.getJSONObject("play_addr");
            if (playAddr != null) {
                Long size = playAddr.getLong("data_size");
                String specifications = playAddr.getInt("width", 0) + " × " + playAddr.getInt("height", 0);
                JSONArray urlList = playAddr.getJSONArray("url_list");
                if (urlList != null) {
                    String coverUrl = images.isEmpty() ? null : images.get(images.size() - 1).getUrl();
                    for (int i = 0; i < urlList.size(); i++) {
                        DouYinWork.Video vid = new DouYinWork.Video();
                        vid.setSpecifications(specifications);
                        vid.setSize(size);
                        vid.setUrl(urlList.getStr(i));
                        vid.setCover(coverUrl);
                        videos.add(vid);
                    }
                }
            }
        }
        if (!videos.isEmpty()) video.setVideos(videos);
        return video;
    }

    private static DouYinWork buildImageWork(JSONObject detail) {
        DouYinWork work = new DouYinWork(Work.Type.Image);
        work.setTitle(titleOf(detail));
        work.setCreateTime(TimeUtil.toTime(new Date(detail.getLong("create_time") * 1000)));
        JSONObject author = detail.getJSONObject("author");
        if (author != null) work.parseAuthor(author);
        JSONObject statistics = detail.getJSONObject("statistics");
        if (statistics != null) work.parseCounter(statistics);
        JSONObject music = detail.getJSONObject("music");
        if (music != null) {
            work.setAudioUrl(firstUrl(music.getJSONObject("play_url"), "url_list"));
        }

        JSONArray imagesObj = detail.getJSONArray("images");
        List<DouYinWork.Image> images = new ArrayList<>();
        List<DouYinWork.Video> videos = new ArrayList<>();
        if (imagesObj != null) {
            for (int i = 0; i < imagesObj.size(); i++) {
                JSONObject img = imagesObj.getJSONObject(i);
                DouYinWork.Image image = new DouYinWork.Image();
                image.setUrl(firstUrl(img, "url_list"));
                image.setSpecifications(img.getInt("width", 0), img.getInt("height", 0));
                images.add(image);

                JSONObject vid = img.getJSONObject("video");
                if (vid != null) {
                    JSONObject playAddr = vid.getJSONObject("play_addr");
                    if (playAddr != null) {
                        DouYinWork.Video video = new DouYinWork.Video();
                        video.setUrl(firstUrl(playAddr, "url_list"));
                        video.setSize(playAddr.getLong("data_size"));
                        video.setSpecifications(playAddr.getInt("width", 0), playAddr.getInt("height", 0));
                        JSONObject cover = vid.getJSONObject("cover");
                        video.setCover(cover == null ? null : firstUrl(cover, "url_list"));
                        videos.add(video);
                    }
                }
            }
        }
        work.setImages(images);
        if (!videos.isEmpty()) work.setVideos(videos);
        return work;
    }

    private static String titleOf(JSONObject detail) {
        String title = detail.getStr("preview_title");
        return StrUtil.isBlank(title) ? detail.getStr("desc") : title;
    }

    private static String firstUrl(JSONObject obj, String arrayName) {
        if (obj == null) return null;
        JSONArray urls = obj.getJSONArray(arrayName);
        return urls == null || urls.isEmpty() ? null : urls.getStr(0);
    }


    private static DouYinWork handleVideoData(String data) {
        DouYinWork video = new DouYinWork(Work.Type.Video);
        String bodyError = checkBody(data, "视频详情接口");
        if (bodyError != null) {
            throw new RuntimeException(bodyError);
        }
        JSONConfig jsonConfig = new JSONConfig();
        jsonConfig.setIgnoreError(true);
        if (JSONUtil.isTypeJSON(data)) {
            JSONObject obj = JSONUtil.parseObj(data, jsonConfig);
//            System.out.println(obj);
            if (obj.getInt("status_code") == 0) {
                JSONObject awemeDetail = obj.getJSONObject("aweme_detail");
                if (awemeDetail != null) {
                    video.setTitle(awemeDetail.getStr("preview_title"));
                    video.setCreateTime(TimeUtil.toTime(new Date(awemeDetail.getLong("create_time") * 1000)));
                    JSONObject author = awemeDetail.getJSONObject("author");
                    video.parseAuthor(author);
                    JSONObject statistics = awemeDetail.getJSONObject("statistics");
                    video.parseCounter(statistics);
                    JSONObject music = awemeDetail.getJSONObject("music");
                    if (music != null) {
                        video.setAudioUrl(music.getJSONObject("play_url").getJSONArray("url_list").getStr(0));
                    }

                    List<DouYinWork.Image> images = new ArrayList<>();
                    JSONObject entries = awemeDetail.getJSONObject("video");
                    DouYinWork.Image image1 = new DouYinWork.Image();
                    DouYinWork.Image image2 = new DouYinWork.Image();
                    JSONObject cover = entries.getJSONObject("cover");
                    image1.setUrl(cover.getJSONArray("url_list").getStr(0));
                    image1.setSpecifications(cover.getInt("width"), cover.getInt("height"));
                    JSONObject dynamicCover = entries.getJSONObject("dynamic_cover");
                    image2.setUrl(dynamicCover.getJSONArray("url_list").getStr(0));
                    image2.setSpecifications(dynamicCover.getInt("width"), dynamicCover.getInt("height"));
                    images.add(image1);
                    images.add(image2);
                    video.setImages(images);

                    List<DouYinWork.Video> videos = new ArrayList<>();
                    JSONObject playAddr = entries.getJSONObject("play_addr");
                    Long size = playAddr.getLong("data_size");
                    String specifications = playAddr.getInt("width") + " × " + playAddr.getInt("height");
                    JSONArray urlList = playAddr.getJSONArray("url_list");
                    for (int i = 0; i < urlList.size(); i++) {
                        DouYinWork.Video vid = new DouYinWork.Video();
                        vid.setSpecifications(specifications);
                        vid.setSize(size);
                        vid.setUrl(urlList.getStr(i));
                        vid.setCover(image2.getUrl());
                        videos.add(vid);
                    }
                    video.setVideos(videos);
                } else {
                    JSONObject entries = obj.getJSONObject("filter_detail");
                    if (entries != null) {
                        throw new RuntimeException(entries.getStr("notice") + "! " + entries.getStr("detail_msg"));
                    }
                }
            }
        } else {
            throw new RuntimeException("解析格式错误，接口结构可能已变更，响应开头：" + brief(data));
        }
        return video;
    }

    private static DouYinWork handleImageData(String data, JSONObject htmlJson) {
        String bodyError = checkBody(data, "图文列表接口");
        if (bodyError != null) {
            throw new RuntimeException(bodyError);
        }
        DouYinWork work = handleImageData(htmlJson);
        JSONConfig jsonConfig = new JSONConfig();
        jsonConfig.setIgnoreError(true);
        if (JSONUtil.isTypeJSON(data)) {
            JSONObject obj = JSONUtil.parseObj(data, jsonConfig);
//            System.out.println(obj);
            if (obj.getInt("status_code") == 0) {
                JSONArray awemeList = obj.getJSONArray("aweme_list");
                if (awemeList != null && !awemeList.isEmpty()) {
                    JSONObject aweme_list = null;
                    String awemeId = htmlJson.getStr("awemeId");
                    for (int i = 0; i < awemeList.size(); i++) {
                        if (awemeId.equals(awemeList.getJSONObject(i).getStr("aweme_id"))) {
                            aweme_list = awemeList.getJSONObject(i);
                            break;
                        }
                    }
                    if (aweme_list == null) return work;
                    JSONObject author = aweme_list.getJSONObject("author");
                    JSONObject statistics = aweme_list.getJSONObject("statistics");
                    work.parseAuthor(author);
                    work.parseCounter(statistics);
                    work.setTitle(aweme_list.getStr("preview_title"));
                    work.setCreateTime(TimeUtil.toTime(new Date(aweme_list.getLong("create_time") * 1000)));
                    JSONObject music = aweme_list.getJSONObject("music");
                    if (music != null && work.getAudioUrl() == null) {
                        work.setAudioUrl(music.getJSONObject("play_url").getJSONArray("url_list").getStr(0));
                    }
                    if (work.getImages() != null) return work;
                    JSONArray imagesObj = aweme_list.getJSONArray("images");
                    if (imagesObj != null && !imagesObj.isEmpty()) {
                        List<DouYinWork.Image> images = new ArrayList<>();
                        List<DouYinWork.Video> videos = new ArrayList<>();
                        for (int i = 0; i < imagesObj.size(); i++) {
                            JSONObject img = imagesObj.getJSONObject(i);
                            DouYinWork.Image image = new DouYinWork.Image();
                            image.setUrl(img.getJSONArray("url_list").getStr(0));
                            image.setSpecifications(img.getInt("width"), img.getInt("height"));
                            images.add(image);
                            JSONObject vid = img.getJSONObject("video");
                            if (vid != null) {
                                DouYinWork.Video video = new DouYinWork.Video();
                                JSONObject playAddr = vid.getJSONObject("play_addr");
                                video.setUrl(playAddr.getJSONArray("url_list").getStr(0));
                                video.setSize(playAddr.getLong("data_size"));
                                video.setSpecifications(playAddr.getInt("width"), playAddr.getInt("height"));
                                video.setCover(vid.getJSONObject("cover").getJSONArray("url_list").getStr(0));
                                videos.add(video);
                            }
                            work.setImages(images);
                            if (!videos.isEmpty()) {
                                work.setVideos(videos);
                            }
                        }

                    }
                }
            }
        } else {
            throw new RuntimeException("解析格式错误，接口结构可能已变更，响应开头：" + brief(data));
        }
        return work;
    }

}
