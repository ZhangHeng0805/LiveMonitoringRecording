package cn.zhangheng.storage.bean;

import lombok.Data;

import java.text.SimpleDateFormat;
import java.util.Date;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: 一次指标采样：某个时刻的在线人数/累计观看/点赞
 */
@Data
public class MetricPoint {

    private long id;
    private long sessionId;
    private String roomId;
    /** 采样时间（毫秒时间戳） */
    private long ts;
    private Integer online;
    private Long totalView;
    private Long likeCount;

    public String getTimeStr() {
        return new SimpleDateFormat("HH:mm:ss").format(new Date(ts));
    }

    public String getDateTimeStr() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(ts));
    }
}
