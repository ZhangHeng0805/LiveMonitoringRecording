package cn.zhangheng.common.policy.count;

/**
 * 指数退避间隔策略。
 *
 * <p>第一次返回 {@code first}，之后每次乘以 {@code multiplier}，达到 {@code max} 后保持不变。
 * 默认从 1000 开始，每次翻倍，最大 60000；这些默认值按毫秒场景设计，
 * 使用其他时间单位时请通过显式构造传入合适的数值。</p>
 *
 * @author ZhangHeng
 * @email zhangheng_0805@163.com
 * @date 2026/12/01 星期二 18:10
 * @version 1.0
 */
public final class ExponentialCountPolicy implements CountPolicy {
    private final long first;
    private final long multiplier;
    private final long max;
    private long current;

    public ExponentialCountPolicy() {
        this(1000, 2, 60000);
    }

    public ExponentialCountPolicy(long first, long multiplier) {
        this(first, multiplier, Long.MAX_VALUE);
    }

    public ExponentialCountPolicy(long first, long multiplier, long max) {
        if (first <= 0) {
            throw new IllegalArgumentException("first 必须大于 0");
        }
        if (multiplier <= 1) {
            throw new IllegalArgumentException("multiplier 必须大于 1");
        }
        if (max < first) {
            throw new IllegalArgumentException("max 不能小于 first");
        }
        this.first = first;
        this.multiplier = multiplier;
        this.max = max;
        this.current = first;
    }

    @Override
    public long nextDelay() {
        long value = current;
        if (current >= max / multiplier) {
            current = max;
        } else {
            current *= multiplier;
        }
        return value;
    }

    @Override
    public void reset() {
        current = first;
    }

    public long getFirst() {
        return first;
    }

    public long getMultiplier() {
        return multiplier;
    }

    public long getMax() {
        return max;
    }
}
