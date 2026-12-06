package cn.zhangheng.record.health;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: 录制健康探针。每个正在监听的房间注册一个，向检查器提供当前状态，
 * 并在判定录制停滞时由检查器回调「重启录制」。
 */
public interface RecordHealthProbe {

    /** 唯一的房间键，重复注册会覆盖 */
    String key();

    /** 当前状态快照，要求快速返回（只在内存里读字段） */
    HealthSnapshot snapshot();

    /**
     * 自动重启录制：实现方负责「停掉当前录制 + 走原有启动流程」，
     * 不允许阻塞检查线程（一般自己起一个后台线程做）。
     */
    default void restartRecording() {
    }
}
