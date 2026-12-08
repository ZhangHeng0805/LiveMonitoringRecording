package cn.zhangheng.record.health;

import cn.zhangheng.record.bean.Setting;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: 一条房间健康检查规则。每个房间各持有一份实例，跨轮次的状态（连续停滞次数、已重启次数等）
 * 放在实现类字段里；调度只有一条线程，实现类不需要自己加锁。
 * 新增检查只需要写一个实现类并在 {@link RoomHealthMonitor} 里挂上，不用再动调度和「下播重置」逻辑。
 */
public interface RoomHealthCheck {

    /**
     * 规则标识，用于日志、面板展示和告警去重
     */
    String code();

    /**
     * 该房间是否启用本规则（读 Setting）
     */
    boolean enabled(Setting setting);

    /**
     * 检查周期（秒），由调度器按房间各自节流
     */
    int intervalSeconds(Setting setting);

    /**
     * 执行一次检查
     */
    void check(RoomHealthContext context);

    /**
     * 清空跨轮次状态（下播、换场时由调度器调用）
     */
    default void reset() {
    }
}
