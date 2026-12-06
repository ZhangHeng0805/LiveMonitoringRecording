package cn.zhangheng.record.health;

import lombok.Data;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: 某一时刻的录制健康快照。由 {@link RecordHealthProbe} 从监听器里取，
 * 检查器只认这份纯数据，不直接碰 Recorder / Room，方便单测与扩展。
 */
@Data
public class HealthSnapshot {

    /** 房间标识，例如 抖音:123456 */
    private String roomKey;
    /** 房间名，用于告警标题 */
    private String roomName;
    private String platform;

    /** 是否正在直播 */
    private boolean living;
    /** 录制开关是否打开（自动录制或手动开录） */
    private boolean recordEnabled;
    /** 是否已提交录制启动任务、仍在创建中 */
    private boolean startPending;
    /** 是否有录制器对象 */
    private boolean recorderPresent;
    /** 录制器是否在跑 */
    private boolean recorderRunning;

    /** 当前录制文件路径 */
    private String saveFilePath;
    /** 已写入字节数 */
    private long sizeBytes;
    /** 录制器统计的已录制时长（毫秒） */
    private long timeMs;
    /** 本路录制启动时间（毫秒时间戳），0 表示还没进入 run() */
    private long recorderStartMs;

    /** 最近一次录制异常时间 */
    private long lastErrorMs;
    /** 统计窗口内的录制异常次数 */
    private int recentErrorCount;
    /** 录制目录剩余空间（字节），-1 表示取不到 */
    private long diskFreeBytes = -1L;

    /** 展示用：房间名 + ID */
    public String displayName() {
        String name = roomName == null || roomName.trim().isEmpty() ? roomKey : roomName;
        return name + " [" + (platform == null ? "" : platform) + "]";
    }
}
