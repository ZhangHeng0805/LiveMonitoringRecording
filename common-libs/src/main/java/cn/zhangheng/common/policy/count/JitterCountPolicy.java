package cn.zhangheng.common.policy.count;

import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 抖动包装策略：在委托策略返回的间隔数值上叠加随机偏移。
 *
 * <p>偏移范围为 {@code [-jitter, +jitter]}，最终结果不会小于 0。
 * 偏移数值的单位与被包装策略保持一致。可用于给固定间隔或指数退避增加抖动，
 * 避免大量任务在同一时间点重试。</p>
 *
 * @author ZhangHeng
 * @email zhangheng_0805@163.com
 * @date 2026/12/01 星期二 18:10
 * @version 1.0
 */
public final class JitterCountPolicy implements CountPolicy {
    private final CountPolicy delegate;
    private final long jitter;

    public JitterCountPolicy(CountPolicy delegate, long jitter) {
        this.delegate = Objects.requireNonNull(delegate, "delegate 不能为空");
        if (jitter < 0) {
            throw new IllegalArgumentException("jitter 不能小于 0");
        }
        this.jitter = jitter;
    }

    @Override
    public long nextDelay() {
        long base = delegate.nextDelay();
        if (jitter == 0) {
            return base;
        }

        long offset;
        if (jitter == Long.MAX_VALUE) {
            offset = ThreadLocalRandom.current().nextLong();
        } else {
            offset = ThreadLocalRandom.current().nextLong(-jitter, jitter + 1);
        }

        long result;
        try {
            result = Math.addExact(base, offset);
        } catch (ArithmeticException e) {
            result = offset > 0 ? Long.MAX_VALUE : Long.MIN_VALUE;
        }
        return Math.max(0, result);
    }

    @Override
    public void reset() {
        delegate.reset();
    }

    public CountPolicy getDelegate() {
        return delegate;
    }

    public long getJitter() {
        return jitter;
    }
}
