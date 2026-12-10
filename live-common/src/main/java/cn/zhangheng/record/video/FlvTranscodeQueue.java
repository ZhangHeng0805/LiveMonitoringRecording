package cn.zhangheng.record.video;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * FLV → MP4 的进程级串行队列。
 * <p>
 * 原来每个录制文件都 {@code new Thread(...)} 直接转码：房间多、同时下播时会并发起大量 ffmpeg，
 * CPU/磁盘被抢满反而拖慢录制收尾；退出时也只能等到「最后一个」实例。
 * 这里统一收口成一条队列：
 * <ul>
 *     <li>固定 1 个守护线程串行转码，避免并发抢占（-c copy 本身很快，串行足够）；</li>
 *     <li>等待队列有上限，满了由调用方直接按原文件登记，绝不丢录像；</li>
 *     <li>暴露当前运行任务，停止监听时只等「真在转码」的那一个，排队中的不阻塞接口；</li>
 *     <li>守护线程不阻止进程退出，退出前由宿主调用 {@link #awaitIdle(long)} 给一个有限宽限。</li>
 * </ul>
 *
 * @author: ZhangHeng
 */
public final class FlvTranscodeQueue {

    private static final Logger log = LoggerFactory.getLogger(FlvTranscodeQueue.class);

    /** 等待队列上限：超过后调用方直接按原文件登记 */
    private static final int MAX_PENDING = 32;

    /** 当前正在执行的任务（排队中的不算），用于停止监听时判断要不要等 */
    private static final AtomicReference<Future<?>> RUNNING = new AtomicReference<>();

    private static final ThreadPoolExecutor WORKER;

    static {
        WORKER = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(MAX_PENDING),
                r -> {
                    Thread t = new Thread(r, "flv-transcode");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    private FlvTranscodeQueue() {
    }

    /**
     * 提交一个转码任务
     *
     * @param taskName 仅用于日志（建议带房间名/文件名）
     * @param task     转码逻辑
     * @return 已入队返回任务句柄；队列已满返回 null，调用方应回退为「按原文件登记」
     */
    public static Future<?> submit(String taskName, Runnable task) {
        if (task == null) {
            return null;
        }
        FutureTask<Void> future = new FutureTask<Void>(task, null) {
            @Override
            public void run() {
                RUNNING.set(this);
                try {
                    super.run();
                } finally {
                    RUNNING.compareAndSet(this, null);
                }
            }
        };
        try {
            WORKER.execute(future);
            return future;
        } catch (RejectedExecutionException e) {
            log.warn("转码队列已满（等待 {} 个），跳过转码：{}", MAX_PENDING, taskName);
            return null;
        }
    }

    /** 指定任务是否正在执行（排队中返回 false） */
    public static boolean isRunning(Future<?> future) {
        return future != null && RUNNING.get() == future;
    }

    /** 是否还有转码任务在跑或排队 */
    public static boolean isBusy() {
        return WORKER.getActiveCount() > 0 || !WORKER.getQueue().isEmpty();
    }

    /**
     * 等待队列清空，最多等 timeoutMs；返回是否已清空。
     * 仅用于进程退出前的有限宽限，不能用来无限阻塞停止接口。
     */
    public static boolean awaitIdle(long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMs);
        while (System.currentTimeMillis() < deadline) {
            if (!isBusy()) {
                return true;
            }
            try {
                TimeUnit.MILLISECONDS.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return !isBusy();
    }
}
