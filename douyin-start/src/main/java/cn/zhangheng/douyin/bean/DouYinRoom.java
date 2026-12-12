package cn.zhangheng.douyin.bean;


import cn.hutool.core.annotation.PropIgnore;
import cn.hutool.core.util.StrUtil;
import cn.zhangheng.browser.bean.BrowserAPI;
import cn.zhangheng.browser.cookie.CookieJar;
import cn.zhangheng.browser.cookie.CookiePlatform;
import cn.zhangheng.common.jmx.JmxAttribute;
import cn.zhangheng.douyin.browser.DouYinAccountPool;
import cn.zhangheng.record.bean.Room;
import cn.zhangheng.record.bean.RoomSetting;
import cn.zhangheng.record.bean.Setting;
import cn.zhangheng.record.util.StatNumberUtil;
import cn.zhangheng.record.WebSocketModel;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/05/11 星期日 02:23
 * @version: 1.0
 * @description: 直播间
 */
@Getter
@Setter
@ToString
public class DouYinRoom extends Room {
    private static final Logger log = LoggerFactory.getLogger(DouYinRoom.class);

    @PropIgnore
    private BrowserAPI browserApi;
    /**
     * 数据刷新页已经抓到的弹幕 wss，弹幕线程启动时优先复用，避免再次完整加载直播页。
     * 不参与房间序列化，也不打进 toString，避免 Cookie 出现在日志里。
     */
    @PropIgnore
    @ToString.Exclude
    private volatile WebSocketModel webcastWss;
    @PropIgnore
    @ToString.Exclude
    private volatile long webcastWssTime;
    /**
     * 本场租到的抖音账号 ID 与 Cookie（{@link cn.zhangheng.douyin.browser.DouYinAccountPool}）。
     * 同一账号同一时间只允许一个直播间占用；抢不到就为空，整场走游客。
     */
    @PropIgnore
    @ToString.Exclude
    private volatile String accountId;
    @PropIgnore
    @ToString.Exclude
    private volatile String leasedCookie;
    /** 数据刷新页（游客上下文）当前的 Cookie，弹幕抢不到账号时沿用这份游客身份 */
    @PropIgnore
    @ToString.Exclude
    private volatile String guestCookie;
    @JmxAttribute(desc = "总观看人数")
    //总观看人数
    private volatile String totalUserStr;
    @JmxAttribute(desc = "当前在线人数")
    //当前在线人数
    private volatile String userCountStr;
    @JmxAttribute(desc = "喜欢点赞数")
    //喜欢点赞数
    private volatile long likeCount;
    //直播间封面
    private List<String> coverList;
    @JmxAttribute(desc = "是否运行弹幕监听")
    //弹幕是否运行
    private volatile boolean isSubtitleRunning;
    @JmxAttribute(desc = "直播间统计")
    private DouYinRoomCounter counter;


    public DouYinRoom(String id) {
        super(id);
    }

    /**
     * 与 B 站统一的最高在线字段：取本次直播 counter 里的峰值。
     */
    @JmxAttribute(desc = "最高在线人数")
    public long getMaxOnlineCount() {
        DouYinRoomCounter c = getCounter();
        return c == null ? 0 : c.getMaxOnlineUsers();
    }

    @Override
    public void initSetting(RoomSetting setting) {
        if (setting != null && setting.isGuestOnly()) {
            // 房间显式选了「不使用账号 Cookie」：清掉已注入的登录态并交还账号租约，
            // 后面的接口请求、浏览器、弹幕连接都按游客走，不再从账号池抢账号
            DouYinAccountPool.releaseFor(this);
            setCookie(null);
            return;
        }
        String cookie = Setting.parseCookie(setting.getCookie());
        if (StrUtil.isBlank(cookie)) {
            // 房间没配 Cookie 时用平台登录池（DouYinLogin 的产物），
            // 这样接口请求、弹幕直连、浏览器都能带同一份登录态
            cookie = CookieJar.get(CookiePlatform.DouYin);
        }
        if (StrUtil.isNotBlank(cookie)) {
            setCookie(cookie);
        }
    }


    @Override
    public String getCover() {
        if (coverList != null && !coverList.isEmpty()) {
            return coverList.get(0);
        } else {
            return null;
        }
    }

    @Override
    public String initRoomUrl() {
        this.platform = Platform.DouYin;
        return getPlatform().getMainUrl() + getId();
    }

    /**
     * 抖音页面统计是「1.2万」这类中文单位文本，统一解析成数值供存储使用
     */
    @Override
    public Map<String, Long> getStatSnapshot() {
        Map<String, Long> stat = new HashMap<>();
        putIfNotNull(stat, STAT_ONLINE, StatNumberUtil.parse(getUserCountStr()));
        putIfNotNull(stat, STAT_TOTAL, StatNumberUtil.parse(getTotalUserStr()));
        putIfNotNull(stat, STAT_LIKE, getLikeCount());
        return stat;
    }

    private static void putIfNotNull(Map<String, Long> target, String key, Long value) {
        if (value != null) {
            target.put(key, value);
        }
    }

    @Override
    public Map<String, String> getRequestHead() {
        Map<String, String> header = super.getRequestHead();
        header.put("Referer", getPlatform().getMainUrl() + getId());
        header.put("Origin", getPlatform().getMainUrl());
        if (getBrowserApi() != null && getBrowserApi().getHeaders() != null) {
            header.put("User-Agent", getBrowserApi().getHeaders().get("user-agent"));
        }
        return header;
    }

    @Override
    public void reset() {
        super.reset();
        setTotalUserStr(null);
        setUserCountStr(null);
        setCoverList(null);
        setBrowserApi(null);
        setWebcastWss(null);
        setWebcastWssTime(0);
        setGuestCookie(null);
        // 新一轮监听开始前把上一轮可能残留的账号租约还回池里（按房间 key 释放，重复调用安全）。
        // 只清引用不释放会让账号在进程内永远显示被占用，后面的直播间再也抢不到它。
        DouYinAccountPool.releaseFor(this);
    }

}
