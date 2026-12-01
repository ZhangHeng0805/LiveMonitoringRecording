package cn.zhangheng.common.task;

import cn.zhangheng.common.jmx.JmxAttribute;
import cn.zhangheng.common.jmx.JmxOperation;
import cn.zhangheng.common.jmx.JmxRegisterUtil;
import cn.zhangheng.common.policy.count.CountPolicy;
import cn.zhangheng.common.policy.count.FixedCountPolicy;
import com.zhangheng.util.TimeUtil;
import lombok.Getter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.management.ObjectName;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.*;
import java.util.function.Supplier;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 异步任务队列，支持优先级、重试和监控指标。
 *
 * <p>重试间隔由 {@link CountPolicy} 生成。由于策略是有状态的，构造时传入的是策略工厂，
 * 每个任务提交时会创建一个独立策略，避免多个任务共享同一套递增序列。</p>
 *
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/07/21 星期一 10:14
 * @version: 1.0
 * @description:
 */
public class AsyncTaskQueue {
    protected final Logger log = LoggerFactory.getLogger(this.getClass());

    // ========== 配置参数 ==========
    @JmxAttribute(desc = "核心线程数")
    @Getter
    private final int corePoolSize;
    @Getter
    @JmxAttribute(desc = "任务队列容量")
    private final int queueCapacity;
    // 重试配置
    @Getter
    @JmxAttribute(desc = "最大重试次数")
    private final int maxRetryTimes;
    private final Supplier<CountPolicy> retryPolicyFactory;
    private final TimeUnit retryTimeUnit;

    // ========== 线程池核心组件 ==========
    private final PriorityBlockingQueue<Runnable> taskQueue;
    private final ThreadPoolExecutor executorService;
    private final AtomicBoolean isRunning;

    // ========== 监控指标埋点（原子安全） ==========
    // 任务总数、成功数、失败数
    private final AtomicLong totalTaskCount = new AtomicLong(0);
    private final AtomicLong successTaskCount = new AtomicLong(0);
    private final AtomicLong failTaskCount = new AtomicLong(0);
    // 耗时统计 毫秒
    private final AtomicLong totalCostTimeMs = new AtomicLong(0);
    private final AtomicLong maxCostTimeMs = new AtomicLong(0);

    // 全局线程命名计数器
    private final AtomicInteger GLOBAL_THREAD_COUNTER = new AtomicInteger(0);

    // 拒绝策略
    private static final RejectedExecutionHandler QUEUE_FULL_HANDLER = (r, executor) -> {
        BlockingQueue<?> queue = executor.getQueue();
        throw new RejectedExecutionException(
                String.format("优先级队列已满,容量:%d,当前排队:%d", queue.remainingCapacity() + queue.size(), queue.size())
        );
    };

    // ========== MBean 注册 ==========
    private ObjectName mbeanObjectName;

    //--------------------------------------------------------------------------
    // 构造器 1：无重试默认配置
    public AsyncTaskQueue(int corePoolSize, int queueCapacity) {
        this(corePoolSize, queueCapacity, 0, 0, "async-task-thread");
    }

    // 构造器 2：固定重试间隔，兼容原有用法，单位毫秒
    public AsyncTaskQueue(int corePoolSize, int queueCapacity, int maxRetryTimes,
                          long retryInterval, String taskName) {
        this(corePoolSize, queueCapacity, maxRetryTimes,
                fixedRetryPolicy(retryInterval), TimeUnit.MILLISECONDS, taskName);
    }

    // 构造器 3：自定义重试策略
    public AsyncTaskQueue(int corePoolSize, int queueCapacity, int maxRetryTimes,
                          Supplier<CountPolicy> retryPolicyFactory, TimeUnit retryTimeUnit,
                          String taskName) {
        // 参数校验
        if (corePoolSize <= 0) throw new IllegalArgumentException("核心线程必须>0");
        if (queueCapacity <= 0) throw new IllegalArgumentException("队列容量必须>0");
        if (maxRetryTimes < 0) throw new IllegalArgumentException("重试次数不能为负数");

        this.corePoolSize = corePoolSize;
        this.queueCapacity = queueCapacity;
        this.maxRetryTimes = maxRetryTimes;
        this.retryPolicyFactory = Objects.requireNonNull(retryPolicyFactory, "retryPolicyFactory 不能为空");
        this.retryTimeUnit = Objects.requireNonNull(retryTimeUnit, "retryTimeUnit 不能为空");
        this.isRunning = new AtomicBoolean(false);
        // 初始化比较器，泛型锁定Runnable，强转取PriorityTask
        Comparator<Runnable> priorityComparator = Comparator
                .<Runnable>comparingInt(r -> ((PriorityTask<?>) r).getPriority())
                .reversed()
                .thenComparingInt(r -> ((PriorityTask<?>) r).getCurrentRetry());

        // 优先级队列：容量限制 + 优先级倒序（数字越大优先级越高）
        this.taskQueue = new PriorityBlockingQueue<>(queueCapacity, priorityComparator);

        // 线程工厂
        ThreadFactory threadFactory = new ThreadFactory() {
            private final AtomicInteger seq = new AtomicInteger(0);

            @Override
            public Thread newThread(Runnable r) {
                Thread thread = new Thread(r, taskName + "-" + seq.incrementAndGet());
                thread.setDaemon(false);
                thread.setUncaughtExceptionHandler((t, e) ->
                        LoggerFactory.getLogger(AsyncTaskQueue.class).error("线程[" + t.getName() + "]未捕获异常", e)
                );
                return thread;
            }
        };

        // 初始化线程池
        this.executorService = new ThreadPoolExecutor(
                corePoolSize,
                corePoolSize,
                0L, TimeUnit.MILLISECONDS,
                taskQueue,
                threadFactory,
                QUEUE_FULL_HANDLER
        );
        executorService.prestartAllCoreThreads();

        // 注册JMX MBean
        registerMBean(taskName);
    }

    private static Supplier<CountPolicy> fixedRetryPolicy(long retryInterval) {
        if (retryInterval < 0) throw new IllegalArgumentException("重试间隔不能为负数");
        return () -> new FixedCountPolicy(retryInterval);
    }

    //--------------------------------------------------------------------------
    // 启动,关闭
    public void start() {
        if (isRunning.compareAndSet(false, true)) {
            log.info("异步任务队列启动，核心线程:{},队列容量:{},最大重试:{},重试时间单位:{}",
                    corePoolSize, queueCapacity, maxRetryTimes, retryTimeUnit);
        }
    }

    public boolean shutdown(long timeout, TimeUnit unit) throws InterruptedException {
        if (isRunning.compareAndSet(true, false)) {
            log.debug("开始关闭任务队列，等待超时设置:{} {}", timeout, unit);
            executorService.shutdown();
            boolean finish = executorService.awaitTermination(timeout, unit);
            log.info(finish ? "任务队列关闭全部完成" : "关闭超时，存在未结束任务");
            // 线程池关闭完毕后注销MBean
            unregisterMBean();
            return finish;
        }
        return true;
    }

    public boolean shutdown() throws InterruptedException {
        return shutdown(30, TimeUnit.SECONDS);
    }

    public void forceShutdown() {
        if (isRunning.compareAndSet(true, false)) {
            log.warn("强制关闭队列");
            List<Runnable> unTasks = executorService.shutdownNow();
            log.warn("强制关闭丢弃任务数量:{}", unTasks.size());
            // 强制停止后注销MBean
            unregisterMBean();
        }
    }

    //--------------------------------------------------------------------------
    // 提交入口：带优先级、重试、回调
    public <T> void submit(Task<T> task, TaskCallback<T> callback) {
        submit(task, callback, 5); // 默认优先级5
    }

    public <T> void submit(Task<T> task, TaskCallback<T> callback, int priority) {
        if (!isRunning.get()) {
            throw new IllegalStateException("队列未启动，请先start()");
        }
        if (task == null) {
            throw new IllegalArgumentException("task不能为null");
        }
        CountPolicy retryPolicy = maxRetryTimes > 0 ? newRetryPolicy() : null;
        submit(task, callback, priority, 0, retryPolicy);
    }

    /**
     * 完整提交入口
     *
     * @param task         业务任务
     * @param callback     回调
     * @param priority     优先级 数字越大越优先
     * @param currentRetry 内部递归重试计数，外部传0
     * @param retryPolicy  当前任务独立的重试间隔策略；不重试时为 null
     */
    private <T> void submit(Task<T> task, TaskCallback<T> callback, int priority,
                            int currentRetry, CountPolicy retryPolicy) {
        if (!isRunning.get()) {
            throw new IllegalStateException("队列未启动，请先start()");
        }
        if (task == null) {
            throw new IllegalArgumentException("task不能为null");
        }

        PriorityTask<T> priorityTask = new PriorityTask<>(task, callback, priority, currentRetry, retryPolicy);
        totalTaskCount.incrementAndGet(); // 总任务计数+1

        executorService.execute(priorityTask);
    }

    private CountPolicy newRetryPolicy() {
        CountPolicy policy = retryPolicyFactory.get();
        if (policy == null) {
            throw new IllegalStateException("retryPolicyFactory 不能返回 null");
        }
        return policy;
    }

    //--------------------------------------------------------------------------
    // 监控指标埋点写入
    private void recordSuccess(long costMs) {
        successTaskCount.incrementAndGet();
        totalCostTimeMs.addAndGet(costMs);
        // 更新最大耗时
        long oldMax;
        do {
            oldMax = maxCostTimeMs.get();
        } while (costMs > oldMax && !maxCostTimeMs.compareAndSet(oldMax, costMs));
    }

    private void recordFail() {
        failTaskCount.incrementAndGet();
    }

    //--------------------------------------------------------------------------
    // 获取队列大小
    @JmxAttribute(name = "taskQueueSize", desc = "任务队列大小")
    public int getQueueSize() {
        return taskQueue.size();
    }

    //获取排队剩余容量
    @JmxAttribute(name = "queueRemainingCapacity", desc = "排队剩余容量")
    public int getQueueRemainingCapacity() {
        return queueCapacity - taskQueue.size();
    }

    @JmxAttribute(desc = "是否运行")
    public boolean isRunning() {
        return isRunning.get();
    }

    @JmxAttribute(desc = "是否终止")
    public boolean isTerminated() {
        return executorService.isTerminated();
    }

    @JmxAttribute(desc = "重试时间单位")
    public String getRetryTimeUnit() {
        return retryTimeUnit.name();
    }

    //--------------------------------------------------------------------------
    // JMX MBean 注册
    private void registerMBean(String name) {
        try {
            mbeanObjectName = JmxRegisterUtil.register(this, "AsyncTaskQueueMonitor", "name", name, "instance", String.valueOf(System.identityHashCode(this)));
        } catch (Exception e) {
            log.error("JMX MBean注册失败", e);
        }
    }

    // JMX注销（销毁时调用）
    private void unregisterMBean() {
        try {
            JmxRegisterUtil.unregister(mbeanObjectName);
        } catch (Exception e) {
            log.error("JMX注销异常", e);
        }
        // 置空，防止重复注销
        mbeanObjectName = null;
    }

    //--------------------------------------------------------------------------
    // 内部包装：优先级任务载体
    private class PriorityTask<T> implements Runnable {
        final Task<T> task;
        final TaskCallback<T> callback;
        @Getter
        final int priority;//优先级，越大越高
        @Getter
        final int currentRetry;
        final CountPolicy retryPolicy;

        PriorityTask(Task<T> task, TaskCallback<T> callback, int priority,
                     int currentRetry, CountPolicy retryPolicy) {
            this.task = task;
            this.callback = callback;
            this.priority = priority;
            this.currentRetry = currentRetry;
            this.retryPolicy = retryPolicy;
        }


        @Override
        public void run() {
            long start = System.currentTimeMillis();
            try {
                T result = task.execute();
                recordSuccess(System.currentTimeMillis() - start);
                if (callback != null) {
                    try {
                        callback.onSuccess(result);
                    } catch (Throwable cbEx) {
                        log.error("成功回调异常", cbEx);
                    }
                }
            } catch (Throwable ex) {
                // 判断是否可以重试
                if (currentRetry < maxRetryTimes) {
                    long retryDelay;
                    try {
                        retryDelay = retryPolicy.nextDelay();
                    } catch (Throwable policyEx) {
                        recordFail();
                        log.error("生成重试间隔失败，任务终止", policyEx);
                        if (callback != null) {
                            callback.onFailure(policyEx);
                        }
                        return;
                    }
                    if (retryDelay < 0) {
                        log.warn("重试策略返回负数间隔{}，已按0处理", retryDelay);
                        retryDelay = 0;
                    }
                    log.warn("任务失败，准备第{}次重试，间隔{} {}",
                            currentRetry + 1, retryDelay, retryTimeUnit);
                    // 间隔等待后重新入队
                    if (retryDelay > 0) {
                        try {
                            retryTimeUnit.sleep(retryDelay);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            recordFail();
                            log.warn("任务重试等待被中断，停止重试");
                            if (callback != null) {
                                callback.onFailure(ex);
                            }
                            return;
                        }
                    }
                    // 重新提交重试任务，沿用当前任务的策略实例
                    submit(task, callback, priority, currentRetry + 1, retryPolicy);
                } else {
                    recordFail();
                    log.error("任务重试次数耗尽({})，最终失败", maxRetryTimes, ex);
                    if (callback != null) {
                        callback.onFailure(ex);
                    }
                }
            }
        }
    }

    //==========================================================================
    // 实现 MBean 接口所有指标（供JMX读取）
    @JmxAttribute(name = "totalTaskCount", desc = "任务总数")
    public long getTotalTaskCount() {
        return totalTaskCount.get();
    }

    @JmxAttribute(name = "successTaskCount", desc = "成功任务数")
    public long getSuccessTaskCount() {
        return successTaskCount.get();
    }

    @JmxAttribute(name = "failTaskCount", desc = "失败任务数")
    public long getFailTaskCount() {
        return failTaskCount.get();
    }

    @JmxAttribute(name = "waitingQueueSize", desc = "等待任务数")
    public int getWaitingQueueSize() {
        return getQueueSize();
    }

    @JmxAttribute(name = "totalCostTimeMs", desc = "总耗时")
    public String getTotalCostTimeMs() {
        return TimeUtil.formatMSToCn((int) totalCostTimeMs.get());
    }

    @JmxAttribute(name = "maxCostTimeMs", desc = "最长耗时")
    public String getMaxCostTimeMs() {
        return TimeUtil.formatMSToCn((int) maxCostTimeMs.get());
    }

    @JmxAttribute(name = "avgCostTimeMs", desc = "平均耗时(ms)")
    public double getAvgCostTimeMs() {
        long suc = successTaskCount.get();
        if (suc == 0) return 0.0;
        return (double) totalCostTimeMs.get() / suc;
    }

    @JmxOperation(desc = "重置监控指标")
    public void resetMonitorMetrics() {
        // JMX支持一键重置监控指标
        totalTaskCount.set(0);
        successTaskCount.set(0);
        failTaskCount.set(0);
        totalCostTimeMs.set(0);
        maxCostTimeMs.set(0);
        log.info("监控指标已手动重置");
    }
}
