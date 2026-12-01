package cn.zhangheng.common.policy.count;

/**
 * 线性递增间隔策略。
 *
 * <p>第一次返回 {@code first}，之后每次增加 {@code step}，达到 {@code max} 后保持不变。
 * 例如 {@code new AppendCountPolicy(1000, 1000)} 依次返回 1000、2000、3000...
 * 默认从 1 开始，每次增加 1，不设上限。数值单位由调用方决定。</p>
 *
 * @author ZhangHeng
 * @email zhangheng_0805@163.com
 * @date 2026/12/01 星期二 17:46
 * @version 1.0
 */
public final class AppendCountPolicy implements CountPolicy {
    private final long first;
    private final long step;
    private final long max;
    private long current;

    public AppendCountPolicy() {
        this(1, 1);
    }

    public AppendCountPolicy(long first, long step) {
        this(first, step, Long.MAX_VALUE);
    }

    public AppendCountPolicy(long first, long step, long max) {
        if (first < 0) {
            throw new IllegalArgumentException("first 不能小于 0");
        }
        if (step <= 0) {
            throw new IllegalArgumentException("step 必须大于 0");
        }
        if (max < first) {
            throw new IllegalArgumentException("max 不能小于 first");
        }
        this.first = first;
        this.step = step;
        this.max = max;
        this.current = first;
    }

    @Override
    public long nextDelay() {
        long value = current;
        if (current > max - step) {
            current = max;
        } else {
            current += step;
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

    public long getStep() {
        return step;
    }

    public long getMax() {
        return max;
    }
}
