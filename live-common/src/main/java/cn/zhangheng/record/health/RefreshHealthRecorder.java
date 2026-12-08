package cn.zhangheng.record.health;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: 监听刷新统计器。挂在 RoomService 上，每次 getRoomData 记一笔：
 * 尝试次数、连续失败、最近成功时间、最近失败原因。刷新线程与健康检查线程并发访问，方法都加锁。
 */
public class RefreshHealthRecorder {

    private int attempts;
    private int failures;
    private int consecutiveFailures;
    private long firstAttemptMs;
    private long lastAttemptMs;
    private long lastSuccessMs;
    private long lastFailureMs;
    private long lastCostMs;
    private String lastError;
    /** 本次刷新过程中平台自行上报的失败原因（例如快手风控冷却、抖音接口提示） */
    private String attemptError;
    private boolean running;

    /**
     * 开始一次刷新尝试
     */
    public synchronized void onAttempt() {
        long now = System.currentTimeMillis();
        if (attempts <= 0) {
            firstAttemptMs = now;
        }
        attempts++;
        lastAttemptMs = now;
        running = true;
        attemptError = null;
    }

    /**
     * 平台内部吞掉了异常时，把原因补交给统计器（不改变本次成功/失败判定，只补充原因）
     */
    public synchronized void markFailure(String reason) {
        if (reason != null && !reason.trim().isEmpty()) {
            attemptError = reason.trim();
        }
    }

    /**
     * 一次刷新结束
     *
     * @param updated        是否真的更新了直播间数据
     * @param fallbackReason 失败时的兜底原因，null 表示用默认文案
     * @param costMs         本次耗时
     */
    public synchronized void onFinish(boolean updated, String fallbackReason, long costMs) {
        long now = System.currentTimeMillis();
        running = false;
        lastCostMs = Math.max(0L, costMs);
        String reason = attemptError != null ? attemptError
                : updated ? null
                : (fallbackReason == null || fallbackReason.trim().isEmpty()
                ? "本轮刷新未更新直播数据（接口无返回、请求被跳过或已下播）" : fallbackReason);
        attemptError = null;
        if (reason == null) {
            consecutiveFailures = 0;
            lastSuccessMs = now;
            lastError = null;
        } else {
            consecutiveFailures++;
            failures++;
            lastFailureMs = now;
            lastError = reason;
        }
    }

    /**
     * 读取当前统计（拷贝一份，检查线程不会被刷新线程影响）
     */
    public synchronized RefreshHealthSnapshot snapshot() {
        RefreshHealthSnapshot snapshot = new RefreshHealthSnapshot();
        snapshot.setAttempts(attempts);
        snapshot.setFailures(failures);
        snapshot.setConsecutiveFailures(consecutiveFailures);
        snapshot.setFirstAttemptMs(firstAttemptMs);
        snapshot.setLastAttemptMs(lastAttemptMs);
        snapshot.setLastSuccessMs(lastSuccessMs);
        snapshot.setLastFailureMs(lastFailureMs);
        snapshot.setLastError(lastError);
        snapshot.setLastCostMs(lastCostMs);
        snapshot.setRunning(running);
        return snapshot;
    }
}
