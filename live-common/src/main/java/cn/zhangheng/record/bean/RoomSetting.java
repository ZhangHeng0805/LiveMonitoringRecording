package cn.zhangheng.record.bean;

import cn.hutool.core.annotation.PropIgnore;
import cn.hutool.core.util.StrUtil;
import cn.zhangheng.record.bean.enums.RecordQuality;
import lombok.Data;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;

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
@Slf4j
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
    /**
     * 仅使用游客身份：房间配置里选了「不使用账号 Cookie」时为 true。
     * <p>
     * 此时 {@link #cookie} 为 null，各平台的 initSetting / 账号池都会跳过登录态与账号租约，
     * 直接按游客请求，避免这个房间动用（并占用）登录账号。
     */
    @PropIgnore
    private boolean guestOnly;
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
            String platformCookie = null;
            switch (platform) {
                case Bili:
                    platformCookie = setting.getCookieBili();
                    break;
                case DouYin:
                    platformCookie = setting.getCookieDouYin();
                    break;
                case KuaiShou:
                    platformCookie = setting.getCookieKuaiShou();
                    break;
                default:
                    break;
            }
            if (Setting.isGuestCookie(platformCookie)) {
                // 「仅游客」哨兵值：保留标记，但不把 guest 当成 Cookie 传下去
                roomSetting.guestOnly = true;
                roomSetting.cookie = null;
            } else if (isOtherPlatformFile(platformCookie, platform)) {
                // 选错平台的 Cookie 文件：宁可回落全局，也不能拿 B 站登录态去请求抖音
                log.warn("房间 Cookie 指向其它平台的文件，已忽略：{}（当前平台 {}）", platformCookie, platform);
                roomSetting.cookie = null;
            } else {
                roomSetting.cookie = platformCookie;
            }
        }
        return roomSetting;
    }

    /**
     * Cookie 是否指向别的平台的文件（例如抖音房间配了 {@code file:cookie/Bili.cookie}）。
     * <p>
     * {@link Room.Platform} 的枚举名与 Cookie 文件前缀一致（DouYin / Bili / KuaiShou），
     * 文件名以别的平台名开头就认定是那个平台的登录态；自定义命名不去猜，照旧放行。
     */
    private static boolean isOtherPlatformFile(String cookie, Room.Platform platform) {
        if (StrUtil.isBlank(cookie) || !cookie.startsWith("file:")) {
            return false;
        }
        String path = cookie.substring("file:".length()).trim().replace('\\', '/');
        String name = path.substring(path.lastIndexOf('/') + 1);
        for (Room.Platform other : Room.Platform.values()) {
            if (other == platform) {
                continue;
            }
            if (name.startsWith(other.name())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 房间是否单独配置了通知地址
     */
    public boolean isNotice() {
        return StrUtil.isNotBlank(xiZhiUrl);
    }
}
