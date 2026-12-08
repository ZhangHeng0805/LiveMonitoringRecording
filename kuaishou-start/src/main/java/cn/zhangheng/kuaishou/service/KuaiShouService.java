package cn.zhangheng.kuaishou.service;

import cn.hutool.core.text.UnicodeUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import cn.zhangheng.record.bean.Room;
import cn.zhangheng.record.health.DanmakuHealthSnapshot;
import cn.zhangheng.record.okhttp.OkHttpUtil;
import cn.zhangheng.record.service.RoomService;
import cn.zhangheng.kuaishou.bean.KuaiShouRoom;
import cn.zhangheng.kuaishou.util.InitialStateExtractor;
import cn.zhangheng.record.util.HttpHeaderUtil;
import com.zhangheng.util.ThrowableUtil;
import cn.zhangheng.common.util.TimeSleepUtil;
import cn.zhangheng.common.util.UserAgentUtil;
import okhttp3.Response;
import okhttp3.ResponseBody;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.TimeUnit;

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

    /** 快手返回“请求频繁”后全局冷却，避免所有房间轮流继续触发风控 */
    private static final long FREQUENT_COOLDOWN_MS = TimeUnit.MINUTES.toMillis(3);
    private static volatile long frequentCooldownUntil = 0L;

    private static final UserAgentUtil ua = UserAgentUtil.create(true);
    private final HttpHeaderUtil headerUtil;
    private final KuaiShouSubtitleService subtitleService;


    protected KuaiShouService(KuaiShouRoom room) {
        super(room);
        this.headerUtil = new HttpHeaderUtil(room.getPlatform().getMainUrl());
        headerUtil.setUserAgent(ua.get());
        headerUtil.setSecHeader();
        applyCookie();
        this.subtitleService = new KuaiShouSubtitleService(this, room);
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

    public static void main(String[] args) {
//        KuaiShouRoom room = new KuaiShouRoom("liujian0627");
        KuaiShouRoom room = new KuaiShouRoom("KPL704668133");
//        KuaiShouRoom room = new KuaiShouRoom("3xg62wetq66kquy");
        KuaiShouService service = new KuaiShouService(room);
        String cookieStr1 = service.cookieStr;

        service.getRoomData(false);
        System.out.println(cookieStr1);
        System.out.println(JSONUtil.parseObj(room).toStringPretty());



    }

    @Override
    protected boolean refresh(boolean force) {
        long now = System.currentTimeMillis();
        if (now < frequentCooldownUntil) {
            // 快手已经提示请求频繁，冷却期内直接跳过网络请求；状态保持上一次结果
            long remainSec = TimeUnit.MILLISECONDS.toSeconds(frequentCooldownUntil - now);
            log.debug("快手请求冷却中，跳过本轮刷新，剩余 {} 秒", remainSec);
            markRefreshFailure("快手接口提示请求频繁，处于风控冷却（剩余 " + remainSec + " 秒）");
            return false;
        }
        try {
            return initRoom(getData(), force);
        } catch (Exception e) {
            log.error("快手refresh错误，{}", ThrowableUtil.getAllCauseMessage(e));
            throw new RuntimeException(e);
        } finally {
            if (refreshCounter.get() % 10 == 0) {
                headerUtil.setUserAgent(ua.get());
                headerUtil.setSecHeader();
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
    public DanmakuHealthSnapshot danmakuHealth() {
        return subtitleService.health();
    }

    @Override
    public void restartDanmakuConnection() {
        subtitleService.restartConnection();
    }

    /** 优先使用房间配置的 Cookie；没有配置时使用全局缓存的游客 Cookie。 */
    private void applyCookie() {
        String roomCookie = room.getCookie();
        if (StrUtil.isNotBlank(roomCookie)) {
            headerUtil.setCookie(roomCookie);
            return;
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
                enterFrequentCooldown();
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

    private void enterFrequentCooldown() {
        long until = System.currentTimeMillis() + FREQUENT_COOLDOWN_MS;
        if (until > frequentCooldownUntil) {
            frequentCooldownUntil = until;
            log.warn("快手提示请求频繁，全局暂停请求 {} 秒", TimeUnit.MILLISECONDS.toSeconds(FREQUENT_COOLDOWN_MS));
        }
    }

    static boolean isFrequentCooldown() {
        return System.currentTimeMillis() < frequentCooldownUntil;
    }

    private static boolean looksLikeFrequentRequest(String text) {
        if (StrUtil.isBlank(text)) {
            return false;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        return text.contains("请求频繁")
                || text.contains("访问频繁")
                || text.contains("操作频繁")
                || text.contains("请求过于频繁")
                || text.contains("稍后再试")
                || lower.contains("too many requests")
                || lower.contains("rate limit")
                || lower.contains("captcha");
    }

    private JSONObject getData() {
        String url = room.getRoomUrl();
        awaitRequestSlot();
        try (Response response = OkHttpUtil.getResponse(url, headerUtil.getHeaders())) {
            int code = response.code();
            ResponseBody body = response.body();
            String html = body == null ? "" : body.string();
            if (code == 429 || code == 403) {
                enterFrequentCooldown();
                throw new RuntimeException("快手接口返回 " + code);
            }
            String initialState = InitialStateExtractor.extractInitialState(html);
            if (StrUtil.isBlank(initialState)) {
                if (looksLikeFrequentRequest(html)) {
                    enterFrequentCooldown();
                    throw new RuntimeException("快手返回请求频繁提示");
                }
                log.warn("[{}]获取body异常：{}", code, html);
                return new JSONObject("{}");
            }
            return new JSONObject(initialState);
        } catch (Exception e) {
            throw new RuntimeException("getData", e);
        }
    }

    private boolean initRoom(JSONObject jsonObject, boolean isStream) {
        if (jsonObject == null || jsonObject.isEmpty()) {
            log.warn("获取的JsonObject为空");
            return false;
        }
        JSONObject playList = jsonObject.getJSONObject("liveroom").getJSONArray("playList").getJSONObject(0);

        if (!playList.isNull("errorType")) {
            String error = playList.getJSONObject("errorType").toString();
            log.warn("接口异常：" + error);
            if (looksLikeFrequentRequest(error)) {
                enterFrequentCooldown();
            }
            return false;
        }
        if (playList.getBool("isLiving") != null) {
            room.setLiving(playList.getBool("isLiving"));
        }
        JSONObject author = playList.getJSONObject("author");
        if (room.getNickname() == null) {
            room.setNickname(author.getStr("name"));
        }
        if (room.getAvatar() == null) {
            room.setAvatar(UnicodeUtil.toString(author.getStr("avatar")));
        }
        JSONObject liveStream = playList.getJSONObject("liveStream");
        if (liveStream != null) {
            room.setLiveStreamId(liveStream.getStr("id"));
        }
        if (room.isLiving()) {
            if (room.getTitle() == null) {
                String title = author.getStr("description").replaceAll("[\\n\\r]", "");
                title = title.length() > 100 ? title.substring(0, 100) + "..." : title;
                room.setTitle(title);
            }
            if (room.isLiving() && room.getStartTime() == null) {
                room.setStartTime(new Date(author.getLong("timestamp")));
            }

            if (room.getCover() == null && liveStream != null) {
                room.setCover(UnicodeUtil.toString(liveStream.getStr("poster")));
            }
            JSONObject counts = author.getJSONObject("counts");
            room.setFollowers(counts.getStr("fan"));
            room.setLikeCount(counts.getStr("liked"));

            if (room.getStreams() != null && !isStream) {
                return true;
            }
            if (liveStream != null) {
                initStream(liveStream.getJSONObject("playUrls").getJSONObject("h264"));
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
        headers.put("Referer", room.getRoomUrl());
        headers.put("Origin", Room.Platform.KuaiShou.getMainUrl());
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
                return null;
            }
            int result = data.getInt("result", 0);
            if (result != 1) {
                if (looksLikeFrequentRequest(text) || result == 2) {
                    // recall 的 result=2 表示请求过快；短冷却，避免每个房间继续打
                    enterRecallCooldown();
                }
                log.warn("快手 recall 返回异常：{}", text.length() > 200 ? text.substring(0, 200) : text);
                return null;
            }
            return data;
        } catch (IOException e) {
            String message = e.getMessage() == null ? "" : e.getMessage();
            if (message.contains("429") || message.contains("403")) {
                enterFrequentCooldown();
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
        JSONArray streams = jsonObject.getJSONObject("adaptationSet").getJSONArray("representation");
        Map<String, String> streamMap = new LinkedHashMap<>();
        for (int i = streams.size() - 1; i >= 0; i--) {
            JSONObject stream = streams.getJSONObject(i);
            streamMap.put(stream.getStr("name"), UnicodeUtil.toString(stream.getStr("url")));
        }
        room.setStreams(streamMap);
    }
}
