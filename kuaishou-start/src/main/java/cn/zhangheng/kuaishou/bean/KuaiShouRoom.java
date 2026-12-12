package cn.zhangheng.kuaishou.bean;

import cn.hutool.core.util.StrUtil;
import cn.zhangheng.record.bean.Room;
import cn.zhangheng.record.bean.RoomSetting;
import cn.zhangheng.record.bean.Setting;
import cn.zhangheng.record.util.StatNumberUtil;
import lombok.Getter;
import lombok.Setter;

import java.util.HashMap;
import java.util.Map;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/08/28 星期四 18:59
 * @version: 1.0
 * @description:
 */
@Getter
@Setter
public class KuaiShouRoom extends Room {
    //粉丝数
    private String followers;
    //喜欢点赞数
    private String likeCount;
    //本次直播的 liveStreamId，用于 recall 轮询拉取弹幕
    private String liveStreamId;
    //页面/弹幕推送的当前在线人数（保留原始展示值，如：1.2万）；公开页面通常拿不到
    private volatile String userCountStr;
    //当前在线人数（解析后的数值，用于计算最高在线）
    private volatile Integer onlineCount;
    //本次直播出现过的最高在线人数
    private volatile Integer maxOnlineCount;

    public KuaiShouRoom(String id) {
        super(id);
    }

    @Override
    public void initSetting(RoomSetting setting) {
        if (setting != null && setting.isGuestOnly()) {
            // 仅游客：清掉可能残留的登录 Cookie，实际请求由 KuaiShouService 兜底游客身份
            setCookie(null);
            return;
        }
        String cookie = Setting.parseCookie(setting.getCookie());
        if (StrUtil.isNotBlank(cookie))
            setCookie(cookie);
    }


    @Override
    public String initRoomUrl() {
        this.platform = Platform.KuaiShou;
        return getPlatform().getMainUrl() + "u/" + getId();
    }

    /**
     * 快手在线人数有「解析后 Integer」和「原始文本」两套，优先用 Integer；
     * 点赞数一直是「1.2w」这种文本，需要解析
     */
    @Override
    public Map<String, Long> getStatSnapshot() {
        Map<String, Long> stat = new HashMap<>();
        Long online = getOnlineCount() != null
                ? getOnlineCount().longValue()
                : StatNumberUtil.parse(getUserCountStr());
        if (online != null) {
            stat.put(STAT_ONLINE, online);
        }
        if (getMaxOnlineCount() != null) {
            stat.put(STAT_PEAK, getMaxOnlineCount().longValue());
        }
        Long like = StatNumberUtil.parse(getLikeCount());
        if (like != null) {
            stat.put(STAT_LIKE, like);
        }
        return stat;
    }
}
