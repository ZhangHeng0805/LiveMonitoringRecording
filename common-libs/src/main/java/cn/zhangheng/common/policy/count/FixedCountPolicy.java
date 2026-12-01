package cn.zhangheng.common.policy.count;

/**
 * 固定间隔策略：每次返回相同的间隔数值。
 *
 * <p>数值单位由调用方决定，例如配合 {@code Thread.sleep} 表示毫秒，
 * 配合 {@code TimeUnit.MINUTES.sleep} 表示分钟。</p>
 *
 * @author ZhangHeng
 * @email zhangheng_0805@163.com
 * @date 2026/12/01 星期二 17:52
 * @version 1.0
 */
public final class FixedCountPolicy implements CountPolicy {
    private final long delay;

    public FixedCountPolicy(long delay) {
        if (delay < 0) {
            throw new IllegalArgumentException("delay 不能小于 0");
        }
        this.delay = delay;
    }

    @Override
    public long nextDelay() {
        return delay;
    }

    public long getDelay() {
        return delay;
    }
}
