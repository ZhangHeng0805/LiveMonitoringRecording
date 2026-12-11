package cn.zhangheng.record.bean;

import cn.hutool.core.util.StrUtil;
import cn.zhangheng.common.jmx.JmxAttribute;
import cn.zhangheng.record.bean.enums.RecordQuality;
import lombok.Data;
import lombok.Getter;
import lombok.ToString;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/05/26 星期一 00:40
 * @version: 1.0
 * @description: 直播间抽象类
 */
@Data
@ToString(exclude = {"cookie"})
public abstract class Room {
    private static final Logger log = LoggerFactory.getLogger(Room.class);
    protected String id;

    public void setId(String id) {
        if (StrUtil.isBlank(id)) {
            throw new IllegalArgumentException("id不能为空！");
        }
        this.id = id.trim();
    }

    @JmxAttribute(desc = "直播标题")
    //直播标题
    protected String title;

    @JmxAttribute(desc = "用户名")
    //用户名
    protected String nickname;

    @JmxAttribute(desc = "是否在直播")
    //是否在直播
    protected volatile boolean living;

    public void setLiving(boolean living) {
        this.living = living;
        if (living && startTime == null) {
            startTime = new Date();
        }
    }

    @JmxAttribute(desc = "开始时间")
    //开始时间
    protected Date startTime;
    @JmxAttribute(desc = "更新时间")
    //更新时间
    protected Date updateTime;
    //直播封面url
    protected String cover;
    //用户头像url
    protected String avatar;

    @JmxAttribute(desc = "直播流地址")
    //直播流不同清晰度地址（由高到低排序）
    protected Map<String, String> streams;

    @JmxAttribute(desc = "在线播放流地址")
    // 浏览器在线播放专用流：B 站需要 AVC FLV，录制流仍可用 HEVC
    protected Map<String, String> playStreams;

    @JmxAttribute(desc = "直播间cookie")
    private String cookie;
    @JmxAttribute(desc = "直播间的地址")
    //直播间的地址
    protected String roomUrl;

    @JmxAttribute(desc = "房间设置")
    private volatile RoomSetting setting;

    @JmxAttribute(desc = "直播平台")
    //平台
    protected Platform platform;

    /**
     * 弹幕当前用的是哪种身份：{@code LOGIN} 用户账号、{@code GUEST} 游客，null 表示没连弹幕。
     * 由平台自己的弹幕服务写入，面板据此显示「用户 / 游客」徽标。
     */
    @JmxAttribute(desc = "弹幕连接身份")
    protected volatile String danmakuAccount;

    /** 统计快照键：当前在线人数 */
    public static final String STAT_ONLINE = "online";
    /** 统计快照键：本场最高在线人数 */
    public static final String STAT_PEAK = "peak";
    /** 统计快照键：累计观看人数 */
    public static final String STAT_TOTAL = "total";
    /** 统计快照键：点赞数 */
    public static final String STAT_LIKE = "like";

    /**
     * 平台统计快照：键见 {@link #STAT_ONLINE} 等常量，值为解析后的数字，缺键表示该平台不提供该项。
     * <p>
     * 三个平台的字段形态差别很大（抖音是「1.2万」字符串，B站是 int，快手两者都有），
     * 由各平台自己解析成统一数值，存储层只认键不认平台。
     */
    public Map<String, Long> getStatSnapshot() {
        return Collections.emptyMap();
    }

    public void setSetting(RoomSetting setting) {
        this.setting = setting;
        if (setting != null) {
            initSetting(setting);
        }
    }

    public void setCookie(String cookie) {
        if (StrUtil.isNotBlank(cookie)) {
            this.cookie = cookie;
            log.debug("{}直播间[{}]设置Cookie", getPlatform().name, id);
        } else {
            this.cookie = null;
        }
    }

    public void setNickname(String nickname) {
        if (nickname != null && !"null".equals(nickname)) {
            this.nickname = nickname;
        } else {
            this.nickname = null;
        }
    }

    public Room(String id) {
        this.id = id;
        roomUrl = initRoomUrl();
    }

    /**
     * 初始化房间配置，设置Cookie
     *
     * @param setting 房间级配置
     */
    public abstract void initSetting(RoomSetting setting);


    /**
     * 获取直播流地址：按直播间设置的录制画质在已排序的清晰度档位里挑一个
     * （streams 由各平台按画质从高到低写入）
     *
     * @return
     */
    public String getFlvUrl() {
        Map.Entry<String, String> stream = getSelectedStream();
        return stream == null ? null : stream.getValue();
    }

    /**
     * 按录制画质选出要用的那一路流（键=清晰度名称，值=流地址），没有可用流时返回 null
     */
    public Map.Entry<String, String> getSelectedStream() {
        Map<String, String> streams = getStreams();
        if (streams == null || streams.isEmpty()) {
            return null;
        }
        List<Map.Entry<String, String>> entries = new ArrayList<>(streams.entrySet());
        return entries.get(qualityIndex(entries.size(), getRecordQuality()));
    }

    /**
     * 预览播放、开播通知等场景固定用最高画质那一档，不受录制画质设置影响
     */
    public Map.Entry<String, String> getHighestStream() {
        Map<String, String> streams = getStreams();
        if (streams == null || streams.isEmpty()) {
            return null;
        }
        return streams.entrySet().iterator().next();
    }

    /**
     * 最高画质的流地址（预览/通知用）
     */
    public String getHighestFlvUrl() {
        Map.Entry<String, String> stream = getHighestStream();
        return stream == null ? null : stream.getValue();
    }

    /**
     * 浏览器在线播放用流：平台有单独播放流时优先，否则退回最高画质。
     */
    public String getPlayFlvUrl() {
        Map<String, String> playStreams = getPlayStreams();
        if (playStreams != null && !playStreams.isEmpty()) {
            return playStreams.entrySet().iterator().next().getValue();
        }
        return getHighestFlvUrl();
    }

    /**
     * 录制画质对应的档位下标：最高取第一档，最低取最后一档，中等取中间档（偶数档时偏下）
     */
    public static int qualityIndex(int size, RecordQuality quality) {
        return (quality == null ? RecordQuality.HIGH : quality).indexOf(size);
    }

    /**
     * 直播间当前设置的录制画质，没配置时按最高画质
     */
    public RecordQuality getRecordQuality() {
        RoomSetting setting = getSetting();
        RecordQuality quality = setting == null ? null : setting.getRecordQuality();
        return quality == null ? RecordQuality.HIGH : quality;
    }

    /**
     * 初始化直播间的地址
     *
     * @return
     */
    public abstract String initRoomUrl();

    @Getter
    public enum Platform {
        DouYin("抖音", "https://live.douyin.com/"),
        Bili("Bilibili", "https://live.bilibili.com/"),
        KuaiShou("快手", "https://live.kuaishou.cn/"),
        ;

        private final String name;
        private final String mainUrl;

        Platform(String name, String mainUrl) {
            this.name = name;
            this.mainUrl = mainUrl;
        }

        /** 平台中文名，供日志与历史数据展示 */
        public String getName() {
            return name;
        }

        /** 平台站点首页，拼直播间地址用 */
        public String getMainUrl() {
            return mainUrl;
        }
    }

    /**
     * 获取直播间请求头，可以重新添加
     *
     * @return
     */
    public Map<String, String> getRequestHead() {
        Map<String, String> header = new HashMap<>();
        header.put("User-Agent", Constant.User_Agent);
        if (getCookie() != null) {
            header.put("Cookie", getCookie());
        }
        return header;
    }

    /**
     * 录制/拉流专用请求头。
     * 录制请求直接打 CDN，不需要登录 Cookie；过长的 Cookie 还可能被 FFmpeg 或 CDN 拒绝，
     * 因此这里去掉超长 Cookie，并清理换行等非法头内容。子类可按平台进一步精简。
     */
    public Map<String, String> getRecordRequestHead() {
        Map<String, String> header = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : getRequestHead().entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (StrUtil.isBlank(value)) continue;
            if ("Cookie".equalsIgnoreCase(key) && value.length() > 4000) continue;
            // HTTP 头不允许换行，复制 Cookie 时很容易带进来
            value = value.replace("\r", "").replace("\n", "").trim();
            if (StrUtil.isBlank(value)) continue;
            header.put(key, value);
        }
        return header;
    }

    public String getRoomKey() {
        return platform.name() + "-" + id;
    }

    /**
     * 重置直播间
     */
    public void reset() {
        setStartTime(null);
        setCookie(null);
        setCover(null);
        setAvatar(null);
        setStreams(null);
        setPlayStreams(null);
        setTitle(null);
        setNickname(null);
        setLiving(false);
        setDanmakuAccount(null);
    }
}
