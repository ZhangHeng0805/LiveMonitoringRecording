package cn.zhangheng.common.util;

import cn.zhangheng.common.policy.count.CountPolicy;
import cn.zhangheng.common.policy.count.FixedCountPolicy;

import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * 基于 {@link CountPolicy} 的等待工具类。
 *
 * <p>{@link CountPolicy} 只生成间隔数值，具体时间单位由调用方决定。本工具类负责：
 * 取值、校验、按指定 {@link TimeUnit} 等待，以及统一处理中断。</p>
 *
 * <p>典型用法：</p>
 * <pre>{@code
 * CountPolicy policy = new ExponentialCountPolicy(1, 2, 60);
 * while (retry) {
 *     long delay = TimeSleepUtil.sleep(policy, TimeUnit.SECONDS);
 *     log.warn("等待 {} 秒后重试", delay);
 * }
 * }</pre>
 *
 * <p>同一策略实例有状态，不应在多线程间共享；需要每个任务独立等待序列时，
 * 为每个任务创建独立的 {@link CountPolicy}。</p>
 *
 * @author ZhangHeng
 * @email zhangheng_0805@163.com
 * @date 2026/12/02 星期三
 * @version 1.0
 */
public final class TimeSleepUtil {

    private TimeSleepUtil() {
    }

    /**
     * 按策略等待下一次间隔，默认单位为毫秒。
     *
     * @param policy 间隔策略，不能为 null
     * @return 本次实际等待的数值（单位：毫秒）
     * @throws InterruptedException 当前线程等待时被中断
     */
    public static long sleep(CountPolicy policy) throws InterruptedException {
        return sleep(policy, TimeUnit.MILLISECONDS);
    }

    /**
     * 按策略等待下一次间隔。
     *
     * @param policy 间隔策略，不能为 null
     * @param unit   时间单位，不能为 null
     * @return 本次实际等待的数值（单位由 {@code unit} 决定）
     * @throws InterruptedException 当前线程等待时被中断
     */
    public static long sleep(CountPolicy policy, TimeUnit unit) throws InterruptedException {
        Objects.requireNonNull(policy, "policy 不能为 null");
        Objects.requireNonNull(unit, "unit 不能为 null");

        long delay = policy.nextDelay();
        if (delay < 0) {
            // CountPolicy 约定返回非负数；这里做兜底，避免异常策略导致等待失败
            delay = 0;
        }
        if (delay > 0) {
            unit.sleep(delay);
        }
        return delay;
    }

    /**
     * 按策略等待，忽略中断但保留中断标记。
     *
     * <p>适合放在不便于声明 {@link InterruptedException} 的循环或回调中；
     * 如果当前线程被中断，方法会立即返回 {@code false}，并恢复线程的中断状态。</p>
     *
     * @param policy 间隔策略，不能为 null
     * @param unit   时间单位，不能为 null
     * @return {@code true}=等待完成；{@code false}=等待被中断
     */
    public static boolean sleepQuietly(CountPolicy policy, TimeUnit unit) {
        try {
            sleep(policy, unit);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * 按策略等待，默认单位为毫秒，忽略中断但保留中断标记。
     *
     * @param policy 间隔策略，不能为 null
     * @return {@code true}=等待完成；{@code false}=等待被中断
     */
    public static boolean sleepQuietly(CountPolicy policy) {
        return sleepQuietly(policy, TimeUnit.MILLISECONDS);
    }

    /**
     * 按策略等待，默认单位为毫秒。
     *
     * @param policy 间隔策略，不能为 null
     * @return 本次实际等待的毫秒数
     * @throws InterruptedException 当前线程等待时被中断
     */
    public static long sleepMillis(CountPolicy policy) throws InterruptedException {
        return sleep(policy, TimeUnit.MILLISECONDS);
    }

    /**
     * 按策略等待，单位为秒。
     *
     * @param policy 间隔策略，不能为 null
     * @return 本次实际等待的秒数
     * @throws InterruptedException 当前线程等待时被中断
     */
    public static long sleepSeconds(CountPolicy policy) throws InterruptedException {
        return sleep(policy, TimeUnit.SECONDS);
    }

    /**
     * 固定等待指定秒数，内部复用 {@link FixedCountPolicy}。
     *
     * @param seconds 等待秒数，负数按 0 处理
     * @return 实际等待的秒数
     * @throws InterruptedException 当前线程等待时被中断
     */
    public static long sleepSeconds(long seconds) throws InterruptedException {
        return sleep(new FixedCountPolicy(Math.max(seconds, 0)), TimeUnit.SECONDS);
    }

    /**
     * 固定等待指定秒数，忽略中断但保留中断标记。
     *
     * @param seconds 等待秒数，负数按 0 处理
     * @return {@code true}=等待完成；{@code false}=等待被中断
     */
    public static boolean sleepSecondsQuietly(long seconds) {
        try {
            sleepSeconds(seconds);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * 固定等待指定毫秒数，内部复用 {@link FixedCountPolicy}。
     *
     * @param millis 等待毫秒数，负数按 0 处理
     * @return 实际等待的毫秒数
     * @throws InterruptedException 当前线程等待时被中断
     */
    public static long sleepMillis(long millis) throws InterruptedException {
        return sleep(new FixedCountPolicy(Math.max(millis, 0)), TimeUnit.MILLISECONDS);
    }

    /**
     * 固定等待指定毫秒数，忽略中断但保留中断标记。
     *
     * @param millis 等待毫秒数，负数按 0 处理
     * @return {@code true}=等待完成；{@code false}=等待被中断
     */
    public static boolean sleepMillisQuietly(long millis) {
        try {
            sleepMillis(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * 读取下一次间隔但不等待。
     *
     * @param policy 间隔策略，不能为 null
     * @return 下一次间隔数值；负数按 0 处理
     */
    public static long nextDelay(CountPolicy policy) {
        Objects.requireNonNull(policy, "policy 不能为 null");
        long delay = policy.nextDelay();
        return Math.max(delay, 0);
    }
}
