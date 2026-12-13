package cn.zhangheng.kuaishou.service;

import cn.hutool.core.text.UnicodeUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import cn.zhangheng.browser.cookie.CookieJar;
import cn.zhangheng.browser.cookie.CookiePlatform;
import cn.zhangheng.browser.header.BrowserHeader;
import cn.zhangheng.browser.header.BrowserHeaderStore;
import cn.zhangheng.record.bean.Room;
import cn.zhangheng.record.bean.RoomSetting;
import cn.zhangheng.record.health.DanmakuHealthSnapshot;
import cn.zhangheng.record.health.RiskControlMonitor;
import cn.zhangheng.record.okhttp.OkHttpUtil;
import cn.zhangheng.record.service.RoomService;
import cn.zhangheng.kuaishou.bean.KuaiShouRoom;
import cn.zhangheng.kuaishou.util.InitialStateExtractor;
import cn.zhangheng.record.util.HttpHeaderUtil;
import com.zhangheng.util.ThrowableUtil;
import cn.zhangheng.common.util.TimeSleepUtil;
import okhttp3.Response;
import okhttp3.ResponseBody;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/08/28 星期四 19:09
 * @version: 1.0
 * @description:
 */
public class KuaiShouService extends RoomService<KuaiShouRoom> {
    /** 游客 Cookie 兜底值；首次会优先从快手主页刷新，失败时继续用它 */
    private static volatile String cookieStr = "did=web_bec7a4478cae400ca13b46730b6380ed; clientid=3; did=web_bec7a4478cae400ca13b46730b6380ed; client_key=65890b29; kpn=GAME_ZONE; kwpsecproductname=PCLive; kuaishou.live.bfb1s=3e261140b0cf7444a0ba411c6f227d88; kwssectoken=Unr42xCL187Gl5Y9UahgPIhxv9hE4BGTGme7esVao/zKtIk0pPFyPAFNEtojF6mNm1I7W33Vu/spUe4PKlIHTw==; kwscode=10051eaba4b351a85f5e7cd1a7a8d2e4d12be582296db3cd133b7afa2c78e711; kwfv1=PnGU+9+Y8008S+nH0U+0mjPf8fP08f+98f+nLlwnrIP9+Sw/ZFGfzY+eGlGf+f+e4SGfbYP0QfGnLFwBLU80mYG9pDG/cU8fbDG/QS8BPFPnrU+9LEwerl+9PIGf+jwnbfG/bYPnpf+0H7+/PM+0L7G/8f+/DhwBLUP0zSwBrl+9P=";

    /** 快手页面请求全局限速：多个直播间共用同一个出口 IP，避免同一秒集中刷新 */
    private static final long MIN_REQUEST_INTERVAL_MS = 1500L;
    private static final Object REQUEST_PACING_LOCK = new Object();
    private static volatile long lastRequestAt = 0L;

    /** 游客 Cookie 缓存，避免每个直播间创建服务时都请求一次快手主页 */
    private static final long GUEST_COOKIE_TTL_MS = TimeUnit.MINUTES.toMillis(30);
    private static final long GUEST_COOKIE_FAIL_RETRY_MS = TimeUnit.MINUTES.toMillis(5);
    private static final Object COOKIE_LOCK = new Object();
    private static volatile long cookieExpireAt = 0L;

    /**
     * 快手风控冷却：从 1 分钟起按次翻倍，最长 15 分钟。
     * 快手现在对游客 SSR 页面直接返回 errorType「请求过快」，原来的 3 分钟固定冷却
     * 既不识别这个文案（会每轮继续打页面），也不会在多次失败后真正退避。
     */
    private static final long RISK_BASE_COOLDOWN_MS = TimeUnit.MINUTES.toMillis(1);
    private static final long RISK_MAX_COOLDOWN_MS = TimeUnit.MINUTES.toMillis(15);
    private static final AtomicInteger riskStrike = new AtomicInteger(0);
    private static volatile long frequentCooldownUntil = 0L;
    private static volatile String lastRiskReason = "";

    /** 平台级固定身份：快手 Cookie（含 did/ttwid 类设备标记）与 UA 必须是一套，刷新时不再轮换 */
    private final BrowserHeader header = BrowserHeaderStore.platformHeader("KuaiShou");
    private final HttpHeaderUtil headerUtil;
    private final KuaiShouSubtitleService subtitleService;

    /** 日志节流：同一房间每 30 秒最多打印一次同样的失败，避免风控期刷屏 */
    private static final long WARN_INTERVAL_MS = TimeUnit.SECONDS.toMillis(30);
    private volatile long lastWarnAt = 0L;
    /** 昵称是否只是用房间号占位：页面恢复后要能被真实昵称覆盖 */
    private volatile boolean nicknameFallback = false;


    protected KuaiShouService(KuaiShouRoom room) {
        super(room);
        this.headerUtil = new HttpHeaderUtil(room.getPlatform().getMainUrl());
        applyHeader();
        applyCookie();
        this.subtitleService = new KuaiShouSubtitleService(this, room);
    }

    /**
     * 把平台身份（UA + Client Hints + Accept/Accept-Language）整批写进请求头。
     * 身份只在进程生命周期内固定一份，避免「Cookie 不换而 UA 每 10 次换一次」造成风控。
     */
    private void applyHeader() {
        headerUtil.getHeaders().putAll(header.requestHeaders());
        headerUtil.setUserAgent(header.getUserAgent());
    }

    public KuaiShouRoom getRoom() {
        return room;
    }

    /**
     * 当前请求使用的 Cookie（房间配置优先，否则游客 Cookie）。
     * 供 Playwright 页面复用同一份登录态/游客态，避免拿到的 websocketinfo 与直连 Cookie 不一致。
     */
    public String getCookieHeader() {
        try {
            return headerUtil.getHeaders().get("Cookie");
        } catch (Exception e) {
            return null;
        }
    }

    /** 是否配置了登录 Cookie：游客态快手会隐藏在线人数，也更容易被风控 */
    public boolean hasLoginCookie() {
        if (isGuestOnly()) {
            return false;
        }
        return StrUtil.isNotBlank(room.getCookie()) || StrUtil.isNotBlank(CookieJar.get(CookiePlatform.KuaiShou));
    }

    /** 房间是否显式选了「不使用账号 Cookie」 */
    private boolean isGuestOnly() {
        RoomSetting setting = room.getSetting();
        return setting != null && setting.isGuestOnly();
    }

    public static void main(String[] args) {
//        KuaiShouRoom room = new KuaiShouRoom("liujian0627");
        KuaiShouRoom room = new KuaiShouRoom("KPL704668133");
//        KuaiShouRoom room = new KuaiShouRoom("3xg62wetq66kquy");
        KuaiShouService service = new KuaiShouService(room);
        service.getRoomData(false);
        System.out.println(JSONUtil.parseObj(room).toStringPretty());
    }

    @Override
    protected boolean refresh(boolean force) {
        long now = System.currentTimeMillis();
        if (now < frequentCooldownUntil) {
            // 快手已经提示请求频繁/请求过快，冷却期内直接跳过网络请求；状态保持上一次结果
            long remainSec = TimeUnit.MILLISECONDS.toSeconds(frequentCooldownUntil - now);
            log.debug("快手请求冷却中，跳过本轮刷新，剩余 {} 秒", remainSec);
            markRefreshFailure("快手风控冷却中（" + (StrUtil.isBlank(lastRiskReason) ? "请求过快" : lastRiskReason)
                    + "，剩余 " + remainSec + " 秒）");
            ensureFallbackNickname();
            return false;
        }
        try {
            boolean ok = initRoom(getData(), force);
            if (ok) {
                // 拿到正常数据就重置风控累计次数，下一次被拦重新从 1 分钟开始
                resetRiskControl();
            }
            return ok;
        } catch (RuntimeException e) {
            log.warn("快手refresh错误，{}", ThrowableUtil.getAllCauseMessage(e));
            // 首次请求就被 HTTP 403/429 拦掉时，昵称永远为空会让 MonitorMain 判定初始化失败退出监听
            ensureFallbackNickname();
            throw e;
        } catch (Exception e) {
            log.error("快手refresh错误，{}", ThrowableUtil.getAllCauseMessage(e));
            ensureFallbackNickname();
            throw new RuntimeException(e);
        } finally {
            if (refreshCounter.get() % 10 == 0) {
                applyHeader();
                applyCookie();
            }
        }
    }

    @Override
    public void startSubtitle() {
        subtitleService.startStats();
        subtitleService.startSubtitle();
    }

    /**
     * 手动开启弹幕记录：不改房间设置，仅本次直播内生效
     */
    @Override
    public void forceStartSubtitle() {
        subtitleService.startSubtitle(true);
    }

    @Override
    public void stopSubtitle() {
        subtitleService.stopSubtitle();
    }

    @Override
    public boolean isOpenSubtitle() {
        return subtitleService.isRunning();
    }

    @Override
    public java.nio.file.Path danmakuLogPath() {
        return subtitleService.getChatLogPath();
    }

    @Override
    public DanmakuHealthSnapshot danmakuHealth() {
        return subtitleService.health();
    }

    @Override
    public void restartDanmakuConnection() {
        subtitleService.restartConnection();
    }

    /**
     * Cookie 优先级：房间配置 → 平台主 Cookie 池（浏览器登录/页面回写的那份）→ 游客 Cookie。
     * <p>
     * 中间这层是新增的：用 {@code KuaiShouLogin} 扫码登录后，不必再手动往每个房间粘 Cookie。
     */
    private void applyCookie() {
        // 房间选了「仅游客」：直接跳到最后一层，不读房间 Cookie，也不读平台主 Cookie
        if (!isGuestOnly()) {
            String roomCookie = room.getCookie();
            if (StrUtil.isNotBlank(roomCookie)) {
                headerUtil.setCookie(roomCookie);
                return;
            }
            String jarCookie = CookieJar.get(CookiePlatform.KuaiShou);
            if (StrUtil.isNotBlank(jarCookie)) {
                headerUtil.setCookie(jarCookie);
                return;
            }
        }
        String guestCookie = getGuestCookie();
        if (StrUtil.isNotBlank(guestCookie)) {
            headerUtil.setCookie(guestCookie);
        }
    }

    /**
     * 游客 Cookie 带缓存：30 分钟内多个直播间共用同一份，不再每创建一个 Service 都请求快手主页。
     * 刷新失败时保留旧 Cookie，并缩短到 5 分钟后再试，避免失败后频繁重试。
     */
    private String getGuestCookie() {
        long now = System.currentTimeMillis();
        if (cookieExpireAt > now && StrUtil.isNotBlank(cookieStr)) {
            return cookieStr;
        }
        if (now < frequentCooldownUntil) {
            return cookieStr;
        }
        synchronized (COOKIE_LOCK) {
            now = System.currentTimeMillis();
            if (cookieExpireAt > now && StrUtil.isNotBlank(cookieStr)) {
                return cookieStr;
            }
            if (now < frequentCooldownUntil) {
                return cookieStr;
            }
            String cookie = loadGuestCookie();
            if (StrUtil.isNotBlank(cookie)) {
                cookieStr = cookie;
                cookieExpireAt = now + GUEST_COOKIE_TTL_MS;
            } else {
                // 失败后不要每个房间都重新打一次主页
                cookieExpireAt = now + GUEST_COOKIE_FAIL_RETRY_MS;
            }
            return cookieStr;
        }
    }

    private String loadGuestCookie() {
        awaitRequestSlot();
        headerUtil.removeCookie();
        try (Response response = OkHttpUtil.getResponse(Room.Platform.KuaiShou.getMainUrl(), headerUtil.getHeaders())) {
            if (response.code() == 429 || response.code() == 403) {
                enterFrequentCooldown("刷新游客Cookie HTTP " + response.code());
            }
            return OkHttpUtil.parseResponseCookie(response);
        } catch (Exception e) {
            log.error("刷新cookie错误:{}", ThrowableUtil.getAllCauseMessage(e));
        }
        return null;
    }

    /** 多个快手直播间共用出口 IP，统一把请求起点至少拉开 1.5 秒，避免集中刷新触发风控。 */
    private void awaitRequestSlot() {
        long waitMs;
        synchronized (REQUEST_PACING_LOCK) {
            long now = System.currentTimeMillis();
            long slot = Math.max(now, lastRequestAt + MIN_REQUEST_INTERVAL_MS);
            lastRequestAt = slot;
            waitMs = slot - now;
        }
        if (waitMs > 0 && !TimeSleepUtil.sleepMillisQuietly(waitMs)) {
            throw new IllegalStateException("等待快手请求间隔时被中断");
        }
    }

    private void enterFrequentCooldown(String reason) {
        int strike = riskStrike.incrementAndGet();
        long cooldown = RISK_BASE_COOLDOWN_MS << Math.min(strike - 1, 4);
        if (cooldown > RISK_MAX_COOLDOWN_MS) {
            cooldown = RISK_MAX_COOLDOWN_MS;
        }
        long until = System.currentTimeMillis() + cooldown;
        if (until > frequentCooldownUntil) {
            frequentCooldownUntil = until;
        }
        lastRiskReason = StrUtil.blankToDefault(reason, "请求过快");
        log.warn("快手触发风控（{}），全局暂停请求 {} 秒（连续第 {} 次）",
                lastRiskReason, TimeUnit.MILLISECONDS.toSeconds(cooldown), strike);
        // 纳入统一风控统计：快手有自己的全局冷却，这里只计数，让「验证码/空内容/风控文案」三类命中能一起看
        RiskControlMonitor.record(room.getPlatform(), room.getRoomKey(),
                RiskControlMonitor.Kind.RISK_TEXT, lastRiskReason);
    }

    /** 一次成功刷新后清零风控计数，让后续偶发拦截从最短冷却重新开始 */
    private void resetRiskControl() {
        if (riskStrike.getAndSet(0) > 0) {
            log.info("快手已恢复正常，风控冷却清零");
        }
        frequentCooldownUntil = 0L;
        lastRiskReason = "";
    }

    static boolean isFrequentCooldown() {
        return System.currentTimeMillis() < frequentCooldownUntil;
    }

    static long getCooldownRemainMs() {
        return Math.max(0L, frequentCooldownUntil - System.currentTimeMillis());
    }

    /**
     * 快手风控文案识别：除了「请求频繁」，现在游客页面会直接返回
     * errorType=2「请求过快，请稍后重试」，老代码没有这个词，导致永远不进冷却。
     */
    private static boolean looksLikeFrequentRequest(String text) {
        if (StrUtil.isBlank(text)) {
            return false;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        return text.contains("请求频繁")
                || text.contains("访问频繁")
                || text.contains("操作频繁")
                || text.contains("请求过于频繁")
                || text.contains("请求过快")
                || text.contains("请稍后重试")
                || text.contains("稍后再试")
                || text.contains("滑块")
                || text.contains("验证码")
                || lower.contains("too many requests")
                || lower.contains("rate limit")
                || lower.contains("captcha")
                || lower.contains("400002")
                || lower.contains("\"result\":2");
    }

    private JSONObject getData() {
        String url = room.getRoomUrl();
        awaitRequestSlot();
        try (Response response = OkHttpUtil.getResponse(url, headerUtil.getHeaders())) {
            int code = response.code();
            ResponseBody body = response.body();
            String html = body == null ? "" : body.string();
            if (code == 429 || code == 403) {
                enterFrequentCooldown("页面 HTTP " + code);
                throw new IllegalStateException("快手页面返回 " + code);
            }
            String initialState = InitialStateExtractor.extractInitialState(html);
            if (StrUtil.isBlank(initialState)) {
                if (looksLikeFrequentRequest(html)) {
                    enterFrequentCooldown("页面提示请求过快");
                    throw new IllegalStateException("快手返回请求频繁提示");
                }
                warnThrottled("获取body异常：HTTP {}，页面片段：{}", code, brief(html, 200));
                return new JSONObject("{}");
            }
            return new JSONObject(initialState);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("getData", e);
        }
    }

    private boolean initRoom(JSONObject jsonObject, boolean isStream) {
        if (jsonObject == null || jsonObject.isEmpty()) {
            warnThrottled("获取的JsonObject为空");
            ensureFallbackNickname();
            return false;
        }
        JSONObject liveRoom = jsonObject.getJSONObject("liveroom");
        if (liveRoom == null) {
            warnThrottled("快手页面缺少 liveroom 节点");
            ensureFallbackNickname();
            return false;
        }
        JSONArray playList = liveRoom.getJSONArray("playList");
        if (playList == null || playList.isEmpty()) {
            warnThrottled("快手页面 playList 为空");
            ensureFallbackNickname();
            return false;
        }
        JSONObject play = playList.getJSONObject(0);
        if (play == null) {
            warnThrottled("快手页面 playList[0] 为空");
            ensureFallbackNickname();
            return false;
        }

        if (play.get("errorType") != null) {
            JSONObject error = play.getJSONObject("errorType");
            int type = error == null ? 0 : error.getInt("type", 0);
            String title = error == null ? "" : StrUtil.blankToDefault(error.getStr("title"), "");
            String content = error == null ? "" : StrUtil.blankToDefault(error.getStr("content"), "");
            String detail = (title + " " + content).trim();
            log.warn("快手接口返回异常[type={}]：{}", type, detail);
            markRefreshFailure("快手接口异常[type=" + type + "]：" + detail);
            // 快手未登录游客现在大量返回 type=2「请求过快」，必须按风控处理
            if (type == 2 || type == 400002 || looksLikeFrequentRequest(detail)
                    || looksLikeFrequentRequest(String.valueOf(play.get("errorType")))) {
                enterFrequentCooldown("errorType=" + type + " " + title);
            }
            ensureFallbackNickname();
            return false;
        }

        Boolean living = play.getBool("isLiving");
        if (living != null) {
            boolean wasLiving = room.isLiving();
            room.setLiving(living);
            if (!living) {
                // 下播后旧播放地址已经失效，必须清掉，否则下一场会拿过期地址直接开录
                room.setStreams(null);
            } else if (!wasLiving) {
                // 新一场开播：上一场的流地址/标题/开播时间/在线峰值都不能沿用
                room.setStreams(null);
                room.setStartTime(null);
                room.setTitle(null);
                room.setCover(null);
                room.setLiveStreamId(null);
                room.setUserCountStr(null);
                room.setOnlineCount(null);
                room.setMaxOnlineCount(null);
            }
        }

        JSONObject author = play.getJSONObject("author");
        if (author != null) {
            String name = author.getStr("name");
            if (StrUtil.isNotBlank(name) && (StrUtil.isBlank(room.getNickname()) || nicknameFallback)) {
                room.setNickname(name);
                nicknameFallback = false;
                log.info("快手直播间昵称已更新：{}", name);
            }
            if (StrUtil.isBlank(room.getAvatar())) {
                String avatar = author.getStr("avatar");
                if (StrUtil.isNotBlank(avatar)) {
                    room.setAvatar(UnicodeUtil.toString(avatar));
                }
            }
        }

        JSONObject liveStream = play.getJSONObject("liveStream");
        if (liveStream != null && StrUtil.isNotBlank(liveStream.getStr("id"))) {
            String streamId = liveStream.getStr("id");
            String oldStreamId = room.getLiveStreamId();
            // 极速下播再开播时可能没观察到 isLiving=false，靠 liveStreamId 变化识别换场
            if (StrUtil.isNotBlank(oldStreamId) && !oldStreamId.equals(streamId)) {
                room.setStreams(null);
                room.setStartTime(null);
                room.setTitle(null);
                room.setCover(null);
                room.setUserCountStr(null);
                room.setOnlineCount(null);
                room.setMaxOnlineCount(null);
                log.info("快手直播流已切换（{} -> {}），重置本场数据：{}", oldStreamId, streamId, room.getNickname());
            }
            room.setLiveStreamId(streamId);
        }

        if (room.isLiving()) {
            if (author != null) {
                if (StrUtil.isBlank(room.getTitle())) {
                    String description = author.getStr("description");
                    if (description != null) {
                        String title = description.replaceAll("[\\n\\r]", "");
                        title = title.length() > 100 ? title.substring(0, 100) + "..." : title;
                        room.setTitle(title);
                    }
                }
                if (room.getStartTime() == null) {
                    Long timestamp = author.getLong("timestamp");
                    if (timestamp != null && timestamp > 0) {
                        room.setStartTime(new Date(timestamp));
                    }
                }
                if (room.getCover() == null && liveStream != null) {
                    String poster = liveStream.getStr("poster");
                    if (StrUtil.isNotBlank(poster)) {
                        room.setCover(UnicodeUtil.toString(poster));
                    }
                }
                JSONObject counts = author.getJSONObject("counts");
                if (counts != null) {
                    room.setFollowers(counts.getStr("fan"));
                    room.setLikeCount(counts.getStr("liked"));
                }
            }

            if (room.getStreams() != null && !isStream) {
                return true;
            }
            if (liveStream != null) {
                JSONObject playUrls = liveStream.getJSONObject("playUrls");
                JSONObject h264 = playUrls == null ? null : playUrls.getJSONObject("h264");
                if (h264 != null) {
                    initStream(h264);
                } else {
                    warnThrottled("快手直播流缺少 h264 播放地址");
                }
            }
        }
        return true;
    }

    /**
     * 快手游客弹幕入口：网页实际通过 POST /live_api/liveroom/recall 轮询评论 feed。
     * 这里复用页面的游客 Cookie/请求头，按页面同样的方式取弹幕；不需要 websocketinfo 的签名参数。
     */
    public JSONObject recall(JSONObject cursorMap) throws IOException {
        String liveStreamId = room.getLiveStreamId();
        if (StrUtil.isBlank(liveStreamId)) {
            return null;
        }
        awaitRequestSlot();
        Map<String, String> headers = new HashMap<>(headerUtil.getHeaders());
        headers.put("Accept", "application/json, text/plain, */*");
        headers.put("Content-Type", "application/json");
        headers.put("Referer", "https://live.kuaishou.com/u/" + room.getId());
        // recall 走 live.kuaishou.com，Origin 必须和接口域名一致；用 live.kuaishou.cn 会被当成跨域请求
        headers.put("Origin", "https://live.kuaishou.com");
        JSONObject body = new JSONObject();
        body.set("liveStreamId", liveStreamId);
        body.set("feedTypeCursorMap", cursorMap == null ? new JSONObject().set("1", 0).set("2", 0) : cursorMap);
        try {
            String text = OkHttpUtil.postJson("https://live.kuaishou.com/live_api/liveroom/recall",
                    body.toString(), headers);
            if (StrUtil.isBlank(text)) {
                return null;
            }
            JSONObject json = JSONUtil.parseObj(text);
            JSONObject data = json.getJSONObject("data");
            if (data == null) {
                if (looksLikeFrequentRequest(text)) {
                    enterRecallCooldown();
                }
                warnThrottled("快手 recall 返回异常：{}", brief(text, 200));
                return null;
            }
            int result = data.getInt("result", -1);
            if (result != 1) {
                if (result == 2 || looksLikeFrequentRequest(text)) {
                    // recall 的 result=2 表示请求过快；短冷却，避免每个房间继续打
                    enterRecallCooldown();
                }
                warnThrottled("快手 recall 返回异常(result={})：{}", result, brief(text, 200));
                return null;
            }
            return data;
        } catch (IOException e) {
            String message = e.getMessage() == null ? "" : e.getMessage();
            if (message.contains("429") || message.contains("403")) {
                enterFrequentCooldown("recall HTTP " + message);
            }
            throw e;
        }
    }

    private static final long RECALL_COOLDOWN_MS = TimeUnit.SECONDS.toMillis(60);
    private static volatile long recallCooldownUntil = 0L;

    private void enterRecallCooldown() {
        long until = System.currentTimeMillis() + RECALL_COOLDOWN_MS;
        if (until > recallCooldownUntil) {
            recallCooldownUntil = until;
            log.warn("快手 recall 请求过快，暂停弹幕轮询 {} 秒", TimeUnit.MILLISECONDS.toSeconds(RECALL_COOLDOWN_MS));
        }
    }

    public static boolean isRecallCooldown() {
        return System.currentTimeMillis() < recallCooldownUntil;
    }

    private void initStream(JSONObject jsonObject) {
        JSONObject adaptationSet = jsonObject.getJSONObject("adaptationSet");
        if (adaptationSet == null) {
            warnThrottled("快手直播流缺少 adaptationSet");
            return;
        }
        JSONArray streams = adaptationSet.getJSONArray("representation");
        if (streams == null || streams.isEmpty()) {
            warnThrottled("快手直播流 representation 为空");
            return;
        }
        Map<String, String> streamMap = new LinkedHashMap<>();
        for (int i = streams.size() - 1; i >= 0; i--) {
            JSONObject stream = streams.getJSONObject(i);
            if (stream == null) {
                continue;
            }
            String name = stream.getStr("name");
            String url = stream.getStr("url");
            if (StrUtil.isNotBlank(name) && StrUtil.isNotBlank(url)) {
                streamMap.put(name, UnicodeUtil.toString(url));
            }
        }
        if (!streamMap.isEmpty()) {
            room.setStreams(streamMap);
        }
    }

    /** 同一房间的重复告警做节流，风控期不再每轮刷一条 */
    private void warnThrottled(String pattern, Object... args) {
        long now = System.currentTimeMillis();
        if (now - lastWarnAt < WARN_INTERVAL_MS) {
            return;
        }
        lastWarnAt = now;
        log.warn(pattern, args);
    }

    /**
     * 快手页面被风控时拿不到昵称，先用房间号占位，让监听能正常建立；
     * 页面恢复后 initRoom 会用真实昵称覆盖（nicknameFallback）。
     */
    private void ensureFallbackNickname() {
        if (StrUtil.isNotBlank(room.getNickname())) {
            return;
        }
        String id = room.getId();
        if (StrUtil.isBlank(id)) {
            return;
        }
        room.setNickname(id);
        nicknameFallback = true;
        log.warn("快手页面暂不可用（风控/请求过快），先用房间号作为昵称，页面恢复后自动更新：{}", id);
    }

    private static String brief(String text, int max) {
        if (text == null) {
            return "";
        }
        String oneLine = text.replaceAll("[\\r\\n]+", " ").trim();
        return oneLine.length() > max ? oneLine.substring(0, max) + "..." : oneLine;
    }
}