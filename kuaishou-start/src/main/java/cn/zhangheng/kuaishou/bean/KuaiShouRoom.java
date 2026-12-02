package cn.zhangheng.kuaishou.bean;

import cn.hutool.core.util.StrUtil;
import cn.zhangheng.record.bean.Room;
import cn.zhangheng.record.bean.Setting;
import lombok.Getter;
import lombok.Setter;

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
    public void initSetting(Setting setting) {
        String cookie = Setting.parseCookie(setting.getCookieKuaiShou());
        if (StrUtil.isNotBlank(cookie))
            setCookie(cookie);
    }


    @Override
    public String initRoomUrl() {
        this.platform = Platform.KuaiShou;
        return getPlatform().getMainUrl() + "u/" + getId();
    }
}
