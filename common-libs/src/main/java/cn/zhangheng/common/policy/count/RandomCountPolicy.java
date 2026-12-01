package cn.zhangheng.common.policy.count;

import java.util.concurrent.ThreadLocalRandom;

/**
 * 随机间隔策略：每次在 {@code [min, max]} 范围内返回一个随机间隔数值。
 *
 * <p>适用于需要打散并发请求、避免所有任务同时重试的场景。
 * 数值单位由调用方决定。</p>
 *
 * @author ZhangHeng
 * @email zhangheng_0805@163.com
 * @date 2026/12/01 星期二 18:10
 * @version 1.0
 */
public final class RandomCountPolicy implements CountPolicy {
    private final long min;
    private final long max;

    public RandomCountPolicy(long min, long max) {
        if (min < 0) {
            throw new IllegalArgumentException("min 不能小于 0");
        }
        if (max < min) {
            throw new IllegalArgumentException("max 不能小于 min");
        }
        this.min = min;
        this.max = max;
    }

    @Override
    public long nextDelay() {
        if (min == max) {
            return min;
        }
        if (max == Long.MAX_VALUE) {
            return ThreadLocalRandom.current().nextLong(min, Long.MAX_VALUE);
        }
        return ThreadLocalRandom.current().nextLong(min, max + 1);
    }

    public long getMin() {
        return min;
    }

    public long getMax() {
        return max;
    }
}
