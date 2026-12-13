package cn.zhangheng.bilibili.service;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import cn.zhangheng.bilibili.bean.BiliRoom;
import cn.zhangheng.record.health.DanmakuHealthSnapshot;
import cn.zhangheng.record.okhttp.OkHttpUtil;
import cn.zhangheng.record.service.RoomService;import com.zhangheng.util.TimeUtil;
import com.zhangheng.util.UserAgentUtil;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/05/25 星期日 22:24
 * @version: 1.0
 * @description:
 */
public class BilibiliService extends RoomService<BiliRoom> {

    private final BiliSubtitleService subtitleService;
    private final Map<Integer, String> qn = new HashMap<>();
    private final UserAgentUtil ua = UserAgentUtil.create(true,false);
    private final Map<String, String> header = new HashMap<>();

    public static void main(String[] args) {
        BiliRoom biliRoom = new BiliRoom("55");
        BilibiliService service = new BilibiliService(biliRoom);
        System.out.println(biliRoom);
    }

    public BilibiliService(BiliRoom room) {
        super(room);
        this.subtitleService = new BiliSubtitleService(room);
        header.put("Referer", room.getRoomUrl());
        header.put("User-Agent", ua.get());
        ensureCookie();
        initQn();
        room_init_living();
        room_info();
        user_info();
        if (room.isLiving()) {
            room_stream();
        }
        room.setUpdateTime(new Date());
    }

    private void initQn() {
        qn.put(30000, "杜比");
        qn.put(20000, "4K");
        qn.put(10000, "原画");
        qn.put(400, "蓝光");
        qn.put(250, "超清");
        qn.put(150, "高清");
        qn.put(80, "流畅");
    }

    /**
     * 直播间 Cookie 优先；没配置时使用游客 Cookie，保证请求头里的 Cookie 不为空。
     */
    private void ensureCookie() {
        room.ensureCookie();
        header.put("Cookie", room.getCookie());
    }

    @Override
    protected boolean refresh(boolean force) {
        ensureCookie();
        if (!room.isLiving()) {
            room_init_living();
        }
        if (room.isLiving()) {
            room_info();
            if (force || room.getStreams() == null || room.getStreams().isEmpty()) room_stream();
        }
        if (refreshCounter.get() % 100 == 0) {
            header.put("User-Agent", ua.get());
            ensureCookie();
        }
        return true;
    }

    @Override
    public void startSubtitle() {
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


    public void room_init_living() {
        String url = "https://api.live.bilibili.com/room/v1/Room/room_init?id=" + room.getId();
        try {
            String body = OkHttpUtil.getResponseBody(url, header);
            if (JSONUtil.isTypeJSON(body)) {
                JSONObject entries = JSONUtil.parseObj(body);
                Integer code = entries.getInt("code");
                if (code == 0) {
                    JSONObject data = entries.getJSONObject("data");
                    boolean isLiving = data.getInt("live_status") != 0;
                    room.setLiving(isLiving);
                    if (room.getRoom_id() == null) {
                        room.setRoom_id(data.getStr("room_id"));
                        room.setUid(data.getStr("uid"));
                    }
                } else {
                    String msg = entries.getStr("message");
                    log.warn("room_init_living失败<" + room.getId() + ">: (" + code + ") " + msg);
                    throw new RuntimeException(room.getPlatform().getName() + " [" + room.getId() + "]刷新异常：" + msg);
                }
            } else {
                log.warn("room_init_living<{}>请求失败：{}", room.getId(), body);
            }
        } catch (Exception e) {
            throw new RuntimeException("room_init_living", e);
        }
    }

    private void room_info() {
        String url = "https://api.live.bilibili.com/room/v1/Room/get_info?id=" + room.getId();
        try {
            String body = OkHttpUtil.getResponseBody(url, header);
            if (JSONUtil.isTypeJSON(body)) {
                JSONObject entries = JSONUtil.parseObj(body);
                if (entries.getInt("code") == 0) {
                    JSONObject data = entries.getJSONObject("data");
                    boolean isLiving = data.getInt("live_status") != 0;
                    room.setLiving(isLiving);
                    if (room.getRoom_id() == null) {
                        room.setRoom_id(data.getStr("room_id"));
                        room.setUid(data.getStr("uid"));
                    }
                    if (room.getCover() == null) {
                        room.setCover(data.getStr("user_cover"));
                        room.setTitle(data.getStr("title"));
                    }
                    if (isLiving) {
                        if (room.getStartTime() == null) {
                            room.setStartTime(TimeUtil.toDate(data.getStr("live_time")));
                        }
                        room.setViewers(data.getInt("online"));
                    }
                } else {
                    log.warn("room_info失败：{}", entries.getStr("message"));
                }
            } else {
                log.warn("room_info<{}>请求失败：{}", room.getId(), body);
            }
        } catch (Exception e) {
            throw new RuntimeException("room_info", e);
        }
    }

    private void user_info() {
        String url = "https://api.live.bilibili.com/live_user/v1/Master/info?uid=" + room.getUid();
        try {
            String body = OkHttpUtil.getResponseBody(url, header);
            if (JSONUtil.isTypeJSON(body)) {
                JSONObject entries = JSONUtil.parseObj(body);
                if (entries.getInt("code") == 0) {
                    JSONObject data = entries.getJSONObject("data");
                    JSONObject info = data.getJSONObject("info");
                    room.setNickname(info.getStr("uname"));
                    room.setAvatar(info.getStr("face"));
                    room.setFollowers(data.getInt("follower_num", 0));
                } else {
                    log.warn("user_info失败：{}", entries.getStr("message"));
                }
            } else {
                log.warn("user_info<{}>请求失败：{}", room.getId(), body);
            }
        } catch (Exception e) {
            throw new RuntimeException("user_info", e);
        }
    }


    private void room_stream() {
        // 不要只请求 codec=0（AVC）。B 站对未登录/普通账号的 AVC 限制到 150P，
        // HEVC 码流则可能给到 250（超清），因此这里把所有协议/封装/编码都请求回来，
        // 按 qn 收集所有实际可用的清晰度，而不是只保留最高的一路。
        String api = "https://api.live.bilibili.com/xlive/web-room/v2/index/getRoomPlayInfo"
                + "?room_id=" + room.getRoom_id()
                + "&protocol=0,1&format=0,1,2&codec=0,1&platform=web&pt=web";

        Map<Integer, String> recordUrls = new HashMap<>();
        Map<Integer, String> playUrls = new HashMap<>();
        Map<Integer, Integer> recordPriority = new HashMap<>();
        Set<Integer> acceptQns = new TreeSet<>(Collections.reverseOrder());
        Set<Integer> probedQns = new HashSet<>();
        int initialQn = 10000;

        try {
            JSONObject playurl = requestPlayurl(api, initialQn);
            if (playurl != null) {
                collectStreams(playurl, recordUrls, playUrls, recordPriority, acceptQns);
                probedQns.add(initialQn);
            }

            // 某些画质档位只有单独指定 qn 才会返回；只补请求尚未覆盖的档位，避免重复拉流。
            for (Integer qn : new ArrayList<>(acceptQns)) {
                if (qn == null || probedQns.contains(qn)
                        || recordUrls.containsKey(qn) || playUrls.containsKey(qn)) {
                    continue;
                }
                JSONObject extra = requestPlayurl(api, qn);
                if (extra != null) {
                    collectStreams(extra, recordUrls, playUrls, recordPriority, acceptQns);
                }
                probedQns.add(qn);
            }

            if (recordUrls.isEmpty()) {
                room.setStreams(null);
                room.setPlayStreams(null);
                return;
            }

            // streams 供录制按设置选档，按画质从高到低排列
            List<Integer> recordQns = new ArrayList<>(recordUrls.keySet());
            Collections.sort(recordQns, Collections.reverseOrder());
            Map<String, String> streams = new LinkedHashMap<>();
            for (Integer qn : recordQns) {
                streams.put(qnLabel(qn), recordUrls.get(qn));
            }
            room.setStreams(streams);

            // playStreams 只放浏览器 flv.js 能解码的 AVC + HTTP-FLV，所有可用档位都保留
            List<Integer> playQns = new ArrayList<>(playUrls.keySet());
            Collections.sort(playQns, Collections.reverseOrder());
            Map<String, String> playStreams = new LinkedHashMap<>();
            for (Integer qn : playQns) {
                playStreams.put(qnLabel(qn), playUrls.get(qn));
            }
            room.setPlayStreams(playStreams.isEmpty() ? null : playStreams);

//            log.debug("B站可用画质：{}；播放画质：{}", streams.keySet(),
//                    playStreams.isEmpty() ? "无" : playStreams.keySet());
        } catch (Exception e) {
            throw new RuntimeException("room_stream", e);
        }
    }

    /**
     * 请求指定 qn 的播放信息；qn 只是期望值，B 站可能回退到当前账号能拿到的最高档。
     */
    private JSONObject requestPlayurl(String api, int qn) {
        try {
            String body = OkHttpUtil.getResponseBody(api + "&qn=" + qn, header);
            if (!JSONUtil.isTypeJSON(body)) {
                log.warn("room_stream<{}>请求失败：{}", room.getId(), body);
                return null;
            }
            JSONObject entries = JSONUtil.parseObj(body);
            if (entries.getInt("code") != 0) {
                log.warn("room_stream失败：{}", entries.getStr("message"));
                return null;
            }
            JSONObject data = entries.getJSONObject("data");
            if (data == null) return null;
            JSONObject playurlInfo = data.getJSONObject("playurl_info");
            if (playurlInfo == null) return null;
            return playurlInfo.getJSONObject("playurl");
        } catch (Exception e) {
            log.warn("room_stream请求 qn={} 失败：{}", qn, e.getMessage());
            return null;
        }
    }

    /**
     * 汇总一份 playurl 里所有协议/封装/编码的清晰度。
     */
    private void collectStreams(JSONObject playurl,
                                Map<Integer, String> recordUrls,
                                Map<Integer, String> playUrls,
                                Map<Integer, Integer> recordPriority,
                                Set<Integer> acceptQns) {
        if (playurl == null) return;
        if (playurl.getJSONArray("stream") == null) return;

        for (Object streamObj : playurl.getJSONArray("stream")) {
            JSONObject stream = (JSONObject) streamObj;
            if (stream.getJSONArray("format") == null) continue;
            boolean httpStream = "http_stream".equals(stream.getStr("protocol_name"));
            for (Object formatObj : stream.getJSONArray("format")) {
                JSONObject format = (JSONObject) formatObj;
                if (format.getJSONArray("codec") == null) continue;
                boolean flv = "flv".equals(format.getStr("format_name"));
                for (Object codecObj : format.getJSONArray("codec")) {
                    JSONObject codec = (JSONObject) codecObj;
                    addAcceptQns(codec.getStr("accept_qn"), acceptQns);
                    int qn = codec.getInt("current_qn", 0);
                    if (qn <= 0) continue;
                    String url = buildStreamUrl(codec);
                    if (url == null) continue;

                    String codecName = codec.getStr("codec_name", "");
                    int priority = "hevc".equalsIgnoreCase(codecName) ? 2
                            : ("avc".equalsIgnoreCase(codecName) ? 1 : 0);
                    if (priority > recordPriority.getOrDefault(qn, -1)) {
                        recordUrls.put(qn, url);
                        recordPriority.put(qn, priority);
                    }

                    if ("avc".equalsIgnoreCase(codecName) && httpStream && flv) {
                        if (!playUrls.containsKey(qn)) {
                            playUrls.put(qn, url);
                        }
                    }
                }
            }
        }
    }

    private void addAcceptQns(String acceptQn, Set<Integer> acceptQns) {
        if (acceptQn == null || acceptQn.trim().isEmpty()) return;
        for (String value : acceptQn.trim().split("[,\\s]+")) {
            try {
                acceptQns.add(Integer.parseInt(value));
            } catch (NumberFormatException ignored) {
            }
        }
    }

    private String buildStreamUrl(JSONObject codec) {
        String baseUrl = codec.getStr("base_url");
        if (baseUrl == null || baseUrl.isEmpty()) return null;
        Object urlInfoObj = codec.getJSONArray("url_info") == null
                ? null : codec.getJSONArray("url_info").get(0);
        if (!(urlInfoObj instanceof JSONObject)) return null;
        JSONObject urlInfo = (JSONObject) urlInfoObj;
        String host = urlInfo.getStr("host");
        if (host == null || host.isEmpty()) return null;
        String extra = urlInfo.getStr("extra", "");
        return host + baseUrl + extra;
    }

    private String qnLabel(int qn) {
        String desc = this.qn.get(qn);
        return desc == null ? "清晰度" + qn : desc;
    }


}
