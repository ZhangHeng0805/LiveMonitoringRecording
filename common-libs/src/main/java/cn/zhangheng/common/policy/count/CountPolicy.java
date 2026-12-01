package cn.zhangheng.common.policy.count;

/**
 * 间隔计数策略，用于生成每次等待/重试的间隔数值。
 *
 * <p>本接口只负责生成数值序列，不限定时间单位。调用方使用
 * {@code Thread.sleep(policy.nextDelay())} 时，数值按毫秒解释；
 * 使用 {@code TimeUnit.MINUTES.sleep(policy.nextDelay())} 时，数值按分钟解释。
 * 同一个策略实例应在同一种时间单位下使用，避免混用。</p>
 *
 * <p>每次调用 {@link #nextDelay()} 会取得当前间隔并推进到下一个值；
 * 需要重新开始时调用 {@link #reset()}。实现类返回的值都保证不小于 0。</p>
 *
 * <p>除特别说明外，实现类不保证线程安全。一个策略实例应只在一个任务或一次重试流程中使用；
 * 多线程共享时请由调用方加锁，或为每个线程创建独立实例。</p>
 *
 * @author ZhangHeng
 * @email zhangheng_0805@163.com
 * @date 2026/12/01 星期二 17:43
 * @version 1.0
 */
public interface CountPolicy {
    /**
     * 获取下一次间隔并推进序列。
     *
     * @return 下一次间隔数值，保证 {@code >= 0}；单位由调用方决定
     */
    long nextDelay();

    /**
     * 回到初始状态。无状态策略可以不做任何处理。
     */
    default void reset() {
    }
}
