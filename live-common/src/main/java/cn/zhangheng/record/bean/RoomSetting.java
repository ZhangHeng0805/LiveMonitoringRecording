package cn.zhangheng.record.bean;

import cn.hutool.core.annotation.PropIgnore;
import cn.hutool.core.util.StrUtil;
import cn.zhangheng.record.bean.enums.RecordQuality;
import lombok.Data;
import lombok.ToString;

/**
 * 房间级运行时配置：只保留单个直播间真正会用到的字段。
 * <p>
 * 由全局 {@link Setting} 结合平台裁剪（{@link #from(Setting, Room.Platform)}）而来，
 * 避免每个 {@link Room} 都持有一份包含端口、令牌、告警账号等全局项的完整配置；
 * 全局项（运行模式、浏览器模式、告警渠道参数等）继续由 {@code MonitorMain.setting} 持有。
 *
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/12/08 星期二
 * @version: 1.0
 */
@Data
@ToString(exclude = {"cookie"})
public class RoomSetting {
    /** 监听/刷新间隔（秒） */
    private int delayIntervalSec;
    /** 本轮监听结束后是否继续循环 */
    private boolean isLoop;
    /** 开播后是否自动开启弹幕录制 */
    private boolean openSubtitle;
    /** 录制结束后是否把 flv 转成 mp4 */
    private boolean convertFlvToMp4;
    /** 录制画质，空按最高画质 */
    private RecordQuality recordQuality;
    /** 当前平台生效的 Cookie（可能是 file: 写法，读取时交给 {@link Setting#parseCookie(String)}） */
    @PropIgnore
    private String cookie;
    /** 房间级息知地址，空表示该房间不单独推送 */
    @PropIgnore
    private String xiZhiUrl;
    /** 抖音游客身份复用上限（次），0 表示不轮换 */
    private int douyinGuestRotateTimes = 30;

    /**
     * 从全局配置裁剪出房间级配置
     *
     * @param setting  已经合并过房间覆盖项的全局配置
     * @param platform 房间平台，决定取哪一份 Cookie
     */
    public static RoomSetting from(Setting setting, Room.Platform platform) {
        if (setting == null) {
            return null;
        }
        RoomSetting roomSetting = new RoomSetting();
        roomSetting.delayIntervalSec = setting.getDelayIntervalSec();
        roomSetting.isLoop = setting.isLoop();
        roomSetting.openSubtitle = setting.isOpenSubtitle();
        roomSetting.convertFlvToMp4 = setting.isConvertFlvToMp4();
        roomSetting.recordQuality = setting.getRecordQuality();
        roomSetting.xiZhiUrl = setting.getXiZhiUrl();
        roomSetting.douyinGuestRotateTimes = setting.getDouyinGuestRotateTimes();
        if (platform != null) {
            switch (platform) {
                case Bili:
                    roomSetting.cookie = setting.getCookieBili();
                    break;
                case DouYin:
                    roomSetting.cookie = setting.getCookieDouYin();
                    break;
                case KuaiShou:
                    roomSetting.cookie = setting.getCookieKuaiShou();
                    break;
                default:
                    break;
            }
        }
        return roomSetting;
    }

    /**
     * 房间是否单独配置了通知地址
     */
    public boolean isNotice() {
        return StrUtil.isNotBlank(xiZhiUrl);
    }
}
