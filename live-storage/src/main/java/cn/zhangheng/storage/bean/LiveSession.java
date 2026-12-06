package cn.zhangheng.storage.bean;

import lombok.Data;

import java.text.SimpleDateFormat;
import java.util.Date;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: 一场直播（开播到下播）的聚合记录
 */
@Data
public class LiveSession {

    private long id;
    private String roomId;
    private String platform;
    private String roomName;
    private String title;

    /** 开播时间（毫秒时间戳） */
    private long startedAt;
    /** 下播时间（毫秒时间戳），进行中为 null */
    private Long endedAt;
    /** 时长（秒），进行中为 null，由查询时按当前时间估算 */
    private Long durationSec;

    private Integer peakOnline;
    private Integer lastOnline;
    private Long totalView;
    private Long likeCount;

    private int recordCount;
    private long recordBytes;

    /**
     * 以下字段只在进行中的场次上、由历史接口按当前录制器状态临时补充，不落库。
     * recording：是否正在录制；pending：录制器已创建但尚未进入运行状态。
     */
    private Boolean recording;
    private Boolean recordingPending;
    /** 本次录制已持续毫秒数 */
    private Long recordingMs;
    /** 本次录制已写入字节数 */
    private Long recordingBytes;
    /** 本次录制清晰度，如 原画/蓝光/超清 */
    private String recordingDefinition;

    /** 结束原因：正常下播 / 监听停止 / 进程未正常退出等 */
    private String closeReason;

    /** 是否仍在进行中 */
    public boolean isOngoing() {
        return endedAt == null;
    }

    public String getStartedAtStr() {
        return format(startedAt);
    }

    public String getEndedAtStr() {
        return endedAt == null ? "-" : format(endedAt);
    }

    /**
     * 实际时长：进行中的场次按当前时间算
     */
    public long getEffectiveDurationSec() {
        if (durationSec != null) {
            return durationSec;
        }
        long end = endedAt == null ? System.currentTimeMillis() : endedAt;
        return Math.max(0, (end - startedAt) / 1000);
    }

    public String getDurationStr() {
        long sec = getEffectiveDurationSec();
        long h = sec / 3600;
        long m = (sec % 3600) / 60;
        long s = sec % 60;
        if (h > 0) {
            return String.format("%d小时%02d分", h, m);
        }
        if (m > 0) {
            return String.format("%d分%02d秒", m, s);
        }
        return s + "秒";
    }

    private static String format(long ts) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(ts));
    }
}
