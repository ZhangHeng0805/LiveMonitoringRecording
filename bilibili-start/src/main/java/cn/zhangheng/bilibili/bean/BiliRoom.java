package cn.zhangheng.bilibili.bean;

import cn.hutool.core.util.StrUtil;
import cn.zhangheng.bilibili.util.BiliCookieUtil;
import cn.zhangheng.common.jmx.JmxAttribute;
import cn.zhangheng.record.bean.Room;
import cn.zhangheng.record.bean.RoomSetting;
import cn.zhangheng.record.bean.Setting;
import lombok.Getter;
import lombok.Setter;

import java.util.Map;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/05/25 星期日 22:26
 * @version: 1.0
 * @description:
 */
@Getter
@Setter
public class BiliRoom extends Room {
    private String room_id;
    private String uid;
    @JmxAttribute(desc = "人气值")
    //人气值（room_info.online，非实时在线人数）
    private volatile int viewers;
    //粉丝数
    private int followers;
    @JmxAttribute(desc = "当前在线人数")
    //当前在线人数（ONLINE_RANK_COUNT.online_count）
    private volatile int onlineCount;
    @JmxAttribute(desc = "最高在线人数")
    //本次直播最高在线人数
    private volatile int maxOnlineCount;
    @JmxAttribute(desc = "点赞数")
    //累计点赞数（LIKE_INFO_V3_UPDATE.click_count）
    private volatile long likeCount;
    @JmxAttribute(desc = "礼物数")
    //本次直播累计礼物数量
    private volatile long giftCount;
    @JmxAttribute(desc = "是否运行弹幕监听")
    //弹幕是否运行
    private volatile boolean isSubtitleRunning;


    public BiliRoom(String id) {
        super(id);
    }

    /**
     * 在线人数同时维护本次直播的最高值。
     */
    public void setOnlineCount(int onlineCount) {
        this.onlineCount = Math.max(onlineCount, 0);
        if (this.onlineCount > this.maxOnlineCount) {
            this.maxOnlineCount = this.onlineCount;
        }
    }

    /**
     * 累加礼物数量（SEND_GIFT 的 num，连击/批量按实际数量累加）。
     */
    public void addGiftCount(int count) {
        if (count > 0) {
            this.giftCount += count;
        }
    }

    /**
     * B站三项都是现成数值，直接映射；人气值（viewers）作为累计观看口径
     */
    @Override
    public Map<String, Long> getStatSnapshot() {
        Map<String, Long> stat = new java.util.HashMap<>();
        stat.put(STAT_ONLINE, (long) getOnlineCount());
        stat.put(STAT_PEAK, (long) getMaxOnlineCount());
        stat.put(STAT_TOTAL, (long) getViewers());
        stat.put(STAT_LIKE, getLikeCount());
        return stat;
    }

    @Override
    public void initSetting(RoomSetting setting) {
        // 直播间自己的 Cookie 优先，不能被全局配置覆盖
        ensureCookie();
    }

    /**
     * 确保房间始终有可用 Cookie：房间自己的 > 配置里的（默认 cookie/Bili.cookie，即 BiliLogin 的产物） > 游客 Cookie。
     * reset 会清空房间 Cookie，重新进入直播时也会经过这里恢复。
     */
    public void ensureCookie() {
        RoomSetting setting = getSetting();
        // 房间选了「仅游客」：只看游客 Cookie，不读登录态，也不被配置里的登录 Cookie 顶回来
        if (setting != null && setting.isGuestOnly()) {
            if (StrUtil.isBlank(getCookie()) || "null".equalsIgnoreCase(getCookie())) {
                setCookie(BiliCookieUtil.getGuestCookie());
            }
            return;
        }
        String existing = getCookie();
        if (StrUtil.isNotBlank(existing) && !"null".equalsIgnoreCase(existing)) return;
        String cookie = setting == null ? null : Setting.parseCookie(setting.getCookie());
        if (StrUtil.isBlank(cookie) || "null".equalsIgnoreCase(cookie)) {
            cookie = BiliCookieUtil.getGuestCookie();
        }
        setCookie(cookie);
    }


    @Override
    public String initRoomUrl() {
        this.platform = Platform.Bili;
        return getPlatform().getMainUrl() + getId();
    }

    @Override
    public Map<String, String> getRequestHead() {
        // 防止房间还没走 initSetting 就被取请求头，这里再兜底一次游客 Cookie
        ensureCookie();
        Map<String, String> header = super.getRequestHead();
        header.put("Referer", getPlatform().getMainUrl() + getId());
        header.put("Origin", getPlatform().getMainUrl());
        return header;
    }

    @Override
    public Map<String, String> getRecordRequestHead() {
        // B 站直播流地址本身带签名，CDN 拉流不需要登录 Cookie；
        // 录制裁剪掉 Cookie，避免长 Cookie 触发 FFmpeg/CDN 的请求头长度限制。
        Map<String, String> header = super.getRecordRequestHead();
        header.remove("Cookie");
        return header;
    }

    @Override
    public void reset() {
        super.reset();
        setRoom_id(null);
        setUid(null);
        setViewers(0);
        setFollowers(0);
        setOnlineCount(0);
        setMaxOnlineCount(0);
        setLikeCount(0);
        setGiftCount(0);
        setSubtitleRunning(false);
    }
}
