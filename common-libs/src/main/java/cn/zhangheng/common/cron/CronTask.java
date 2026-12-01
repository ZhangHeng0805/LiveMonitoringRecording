package cn.zhangheng.common.cron;

import cn.zhangheng.common.jmx.JmxAttribute;
import cn.zhangheng.common.jmx.JmxOperation;
import cn.zhangheng.common.jmx.JmxRegisterUtil;
import com.zhangheng.cron.CronExpression;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import javax.management.ObjectName;
import java.text.ParseException;
import java.util.Date;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 基于 {@link CronExpression} 的可启动/停止的定时任务。
 *
 * <p>表达式采用 Quartz 风格，例如每天 04:00:00 执行：{@code 0 0 4 * * ?}。
 * 任务按“上一次执行结束后”计算下一次触发时间，任务执行时间超过间隔时不会补跑历史触发点。</p>
 *
 * <p>默认每个 CronTask 使用独立守护线程池，不与其他任务共享；调用 {@link #close()}
 * 会停止任务并关闭这个自有线程池。如果通过构造方法传入外部线程池，则该线程池由调用方
 * 负责生命周期，本类不会关闭它。</p>
 */
@Slf4j
public class CronTask implements AutoCloseable {
    private static final int DEFAULT_POOL_SIZE = 1;
    @Getter
    @JmxAttribute(desc = "任务名")
    private final String name;
    @Getter
    private final CronExpression cronExpression;
    private final Runnable task;
    private final ScheduledExecutorService executor;
    private final boolean ownsExecutor;
    private final Object lock = new Object();
    // ========== MBean 注册 ==========
    private ObjectName mbeanObjectName;
    /**
     * -- GETTER --
     * 是否处于启动状态（不包括已经停止或表达式耗尽的情况）。
     */
    @Getter
    @JmxAttribute(desc = "是否运行")
    private volatile boolean running = false;
    private volatile ScheduledFuture<?> future;
    private volatile Date nextFireTime;
    // 每次 start/stop 都递增，防止旧任务执行结束后把新一轮任务重复排入
    private volatile long generation = 0;
    // 实际执行次数（含手动 fireNow）和最近一次实际开始执行的时间
    private final AtomicLong triggerCount = new AtomicLong(0);
    private volatile long lastFireTimeMs = 0L;

    /**
     * 使用默认共享线程池。
     *
     * @param name           任务名称，仅用于日志
     * @param cronExpression Quartz 风格 Cron 表达式
     * @param task           到点执行的任务
     * @throws ParseException 表达式非法
     */
    public CronTask(String name, String cronExpression, Runnable task) throws ParseException {
        this(name, new CronExpression(cronExpression), task, null);
    }

    /**
     * 使用默认共享线程池。
     *
     * @param name           任务名称，仅用于日志
     * @param cronExpression 已解析的 Cron 表达式
     * @param task           到点执行的任务
     */
    public CronTask(String name, CronExpression cronExpression, Runnable task) {
        this(name, cronExpression, task, null);
    }

    /**
     * 使用指定线程池。该线程池由调用方负责生命周期，本类不会关闭它。
     */
    public CronTask(String name, CronExpression cronExpression, Runnable task,
                    ScheduledExecutorService executor) {
        this.name = name == null || name.trim().isEmpty() ? "cron-task" : name.trim();
        this.cronExpression = Objects.requireNonNull(cronExpression, "cronExpression");
        this.task = Objects.requireNonNull(task, "task");
        if (executor == null) {
            executor = Executors.newScheduledThreadPool(DEFAULT_POOL_SIZE, r -> {
                Thread t = new Thread(r, "cron-task-thread-" + name);
                t.setDaemon(true);
                return t;
            });
            this.ownsExecutor = true;
        } else {
            this.ownsExecutor = false;
        }
        this.executor = Objects.requireNonNull(executor, "executor");
        registerMBean(name);
    }

    /**
     * 启动任务。重复调用不会重复注册。
     */
    @JmxOperation(desc = "启动任务")
    public void start() {
        long gen;
        synchronized (lock) {
            if (running) {
                return;
            }
            gen = ++generation;
            running = true;
            scheduleNextLocked(gen);
        }
        log.info("[{}] Cron 任务已启动，表达式：{}，下次执行：{}", name,
                cronExpression.getCronExpression(),
                nextFireTime == null ? "无" : nextFireTime);
    }

    /**
     * 停止任务。正在执行的任务不会被强制中断，但执行结束后不会再排下一次。
     */
    @JmxOperation(desc = "停止任务。正在执行的任务不会被强制中断，但执行结束后不会再排下一次")
    public void stop() {
        synchronized (lock) {
            if (!running && future == null) {
                return;
            }
            generation++;
            running = false;
            nextFireTime = null;
            ScheduledFuture<?> current = future;
            future = null;
            if (current != null) {
                current.cancel(false);
            }
        }
        log.info("[{}] Cron 任务已停止", name);
    }

    /**
     * 下一次计划执行时间；没有下一次时返回 null。
     */
    @JmxAttribute(name = "nextFireTime", desc = "下一次计划执行时间")
    public Date getNextFireTime() {
        Date next = nextFireTime;
        return next == null ? null : new Date(next.getTime());
    }

    /**
     * 实际触发次数，包含 Cron 定时触发和 {@link #fireNow()} 手动触发。
     * 统计从任务对象创建开始累计，不会因 stop/start 清零。
     */
    @JmxAttribute(name = "triggerCount", desc = "实际触发次数")
    public long getTriggerCount() {
        return triggerCount.get();
    }

    /**
     * 最近一次实际开始执行的时间；从未触发过时返回 null。
     */
    @JmxAttribute(name = "lastFireTime", desc = "最近一次实际开始执行的时间")
    public Date getLastFireTime() {
        long last = lastFireTimeMs;
        return last <= 0 ? null : new Date(last);
    }

    /**
     * 立即异步执行一次，不影响原有 Cron 计划；用于手动触发、测试。
     */
    @JmxOperation(desc = "立即异步执行一次，不影响原有 Cron 计划；用于手动触发")
    public void fireNow() {
        long gen = generation;
        if (!running) {
            return;
        }
        executor.submit(() -> execute(gen, false));
    }

    private void scheduleNextLocked(long gen) {
        if (!running || gen != generation) {
            return;
        }
        try {
            Date next = cronExpression.getNextValidTimeAfter(new Date());
            if (next == null) {
                running = false;
                nextFireTime = null;
                future = null;
                log.info("[{}] Cron 表达式已没有下一次触发时间，任务结束", name);
                return;
            }
            nextFireTime = next;
            long delayMs = Math.max(0L, next.getTime() - System.currentTimeMillis());
            future = executor.schedule(() -> execute(gen, true), delayMs, TimeUnit.MILLISECONDS);
        } catch (Throwable e) {
            running = false;
            nextFireTime = null;
            future = null;
            log.error("[{}] 计算下一次 Cron 触发时间失败，任务停止", name, e);
        }
    }

    private void execute(long gen, boolean reschedule) {
        if (!running || gen != generation) {
            return;
        }
        long startMs = System.currentTimeMillis();
        lastFireTimeMs = startMs;
        triggerCount.incrementAndGet();
        try {
            task.run();
        } catch (Throwable e) {
            log.error("[{}] Cron 任务执行异常", name, e);
        } finally {
            if (reschedule) {
                synchronized (lock) {
                    if (running && gen == generation) {
                        scheduleNextLocked(gen);
                    }
                }
            }
            log.debug("[{}] Cron 任务执行结束，耗时 {} ms", name, System.currentTimeMillis() - startMs);
        }
    }

    /**
     * 停止任务并释放资源。默认线程池会被关闭；外部传入的线程池不会被关闭。
     */
    @Override
    public void close() {
        stop();
        if (ownsExecutor) {
            executor.shutdown();
        }
        unregisterMBean();
    }

    //--------------------------------------------------------------------------
    // JMX MBean 注册
    private void registerMBean(String name) {
        try {
            mbeanObjectName = JmxRegisterUtil.register(this, "CronTaskMonitor", "name", name, "instance", String.valueOf(System.identityHashCode(this)));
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
}
