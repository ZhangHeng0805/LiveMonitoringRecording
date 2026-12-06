package cn.zhangheng.storage.bean;

import lombok.Data;

import java.text.SimpleDateFormat;
import java.util.Date;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: 一条告警记录。成功与否只记「有没有至少一个渠道送达」，具体渠道结果放在 channels 文本里，
 * 方便历史页直接展示，也方便排查某个渠道为什么没收到。
 */
@Data
public class AlertRecord {

    private Long id;
    /** 告警时间（毫秒时间戳） */
    private long ts;
    /** INFO / WARN / ERROR */
    private String level;
    /** 分类：系统通知 / 监听通知 / 直播通知 */
    private String category;
    /** 来源：房间标识或机器名 */
    private String source;
    /** 去重键，例如 start-timeout / stall / disk-low */
    private String code;
    private String title;
    private String content;
    /** 各渠道结果，形如「息知:成功, 钉钉:失败(404)」 */
    private String channels;
    /** 是否至少一个渠道发送成功 */
    private boolean success;

    public String getTimeStr() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(ts));
    }
}
