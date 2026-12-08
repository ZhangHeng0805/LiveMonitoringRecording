package cn.zhangheng.record.health;

import lombok.Data;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: 监听数据刷新的健康快照。每次 RoomService.getRoomData 都会更新这份统计，
 * 除了「有没有刷新成功」，还保留最近一次失败原因，告警正文直接带上，省得再去翻日志。
 */
@Data
public class RefreshHealthSnapshot {

    /** 累计刷新尝试次数 */
    private int attempts;
    /** 累计失败次数 */
    private int failures;
    /** 当前连续失败次数（成功一次即归零） */
    private int consecutiveFailures;
    /** 第一次刷新尝试的时间，0 表示还没开始 */
    private long firstAttemptMs;
    /** 最近一次刷新尝试的时间 */
    private long lastAttemptMs;
    /** 最近一次刷新成功的时间，0 表示本轮监听内还没成功过 */
    private long lastSuccessMs;
    /** 最近一次刷新失败的时间 */
    private long lastFailureMs;
    /** 最近一次失败原因，成功后退回 null */
    private String lastError;
    /** 最近一次刷新的耗时（毫秒） */
    private long lastCostMs;
    /** 是否正在刷新 */
    private boolean running;
}
