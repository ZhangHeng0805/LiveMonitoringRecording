package cn.zhangheng.record.record;

import cn.zhangheng.record.bean.Room;
import cn.zhangheng.record.bean.Task;
import com.zhangheng.file.FileUtil;
import com.zhangheng.util.ThrowableUtil;
import com.zhangheng.util.TimeUtil;
import lombok.Getter;
import lombok.Setter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.*;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/06/01 星期日 20:13
 * @version: 1.0
 * @description: 录制抽象类
 */
public abstract class Recorder extends Task {
    protected Runnable runnable = null;
    @Getter
    protected final String downloadUrl;//下载地址
    @Getter
    protected final String saveFilePath;//保存文件路径
    @Getter
    protected final String definition;//清晰度
    @Setter
    protected Room room;
    @Setter
    protected ProgressCallback progressCallback = null;
    @Setter
    protected int timeoutSeconds = 0;

    protected Recorder(String downloadUrl, String saveFilePath, String definition) {
        super();
        this.downloadUrl = downloadUrl;
        this.saveFilePath = saveFilePath;
        this.definition = definition;
    }

    public abstract long getTimeMs();

    public abstract long getDownloadSize();

    public abstract String getProgressMsg();

    public abstract void download() throws Exception;

    /**
     * 当前正在写入的文件：普通录制等于 saveFilePath；按大小分段的录制会随分段变化。
     * onComplete/onError 必须用它，否则停止时会把第一段重复登记一次。
     */
    public String getCurrentFilePath() {
        return saveFilePath;
    }

    /** 当前分段已写入的字节数，默认等于总下载量 */
    public long getCurrentSegmentBytes() {
        return getDownloadSize();
    }

    /** 当前分段已录制的时长，默认等于总时长 */
    public long getCurrentSegmentDurationMs() {
        return getTimeMs();
    }

    /**
     * 本录制器自己按文件大小切分的阈值（字节）。返回 0 表示不支持分段，
     * 需要上层在单个文件过大时停掉重开。上层不要再用固定常量判断，
     * 否则会把自己会分段的录制器在第一段切完时误停。
     */
    public long getSegmentLimitBytes() {
        return 0L;
    }

    protected void initRunnable() {
        this.runnable = () -> {
            ScheduledExecutorService executor = null;
            try {
                String threadName = getThreadName();
                Thread.currentThread().setName(threadName);
                // 设置超时控制
                if (timeoutSeconds > 0) {
                    executor = Executors.newSingleThreadScheduledExecutor();
                    executor.schedule(() -> {
                        Thread.currentThread().setName(threadName);
                        stop(false);
                    }, timeoutSeconds, TimeUnit.SECONDS);
                }
                isRunning.set(true);
                startTime = System.currentTimeMillis();
                if (progressCallback != null)
                    progressCallback.onStart(getDownloadUrl(), getSaveFilePath(), getDefinition());
                download();
                endTime = System.currentTimeMillis();
                if (progressCallback != null)
                    progressCallback.onComplete(getCurrentFilePath(), getCurrentSegmentBytes(), getCurrentSegmentDurationMs());
            } catch (Exception e) {
                if (progressCallback != null) {
                    progressCallback.onError(e, getCurrentFilePath());
                } else {
                    throw new RuntimeException(e);
                }
            } finally {
                if (executor != null) {
                    executor.shutdownNow();
                }
                isRunning.set(false);
            }
        };
    }

    private String getThreadName() {
        String threadName;
        if (room != null) {
            threadName = room.getNickname() + "-recorder-" + room.getPlatform().name();
        } else if (saveFilePath.indexOf("[") < saveFilePath.indexOf("]")) {
            String owner = saveFilePath.substring(saveFilePath.indexOf("[") + 1, saveFilePath.indexOf("]"));
            threadName = owner + "-recorder-" + Thread.currentThread().getId();
        } else {
            threadName = "recorder-" + Thread.currentThread().getId();
        }
        return threadName;
    }

    @Override
    public void run(boolean isAsync) throws ExecutionException {
        if (isExecutorShutdown())
            throw new RuntimeException("线程任务已关闭，不能重复运行！");
        initRunnable();
        // 先置运行标记再提交：工作线程可能还没被调度，下面的轮询若读到 false 会直接退出并把线程池 shutdown
        isRunning.set(true);
        Future<?> future;
        try {
            future = submit(runnable);
        } catch (RuntimeException e) {
            isRunning.set(false);
            throw e;
        }
        if (!isAsync) {
            // 带超时轮询：stop() 只做优雅关闭（不中断线程），worker 若卡在流读取，这里每秒醒来一次即可退出，
            // 不会让停止录制无限挂起
            try {
                while (!future.isDone() && isRunning.get()) {
                    try {
                        future.get(1, TimeUnit.SECONDS);
                    } catch (TimeoutException ignored) {
                        // 每秒醒来检查一次运行标记
                    }
                }
            } catch (ExecutionException e) {
                log.error("录制任务异常：{}", ThrowableUtil.getAllCauseMessage(e));
            } catch (CancellationException ignored) {
                // 线程池关闭后任务被取消，属于正常停止流程
            } catch (InterruptedException e) {
                log.error("录制主任务中断：{}", ThrowableUtil.getAllCauseMessage(e));
                Thread.currentThread().interrupt();
            } finally {
                isRunning.set(false);
            }
        }
        releaseExecutor(false);
    }

    @Override
    public void stop(boolean force) {
        super.stop(false);
    }

    public interface ProgressCallback {
        Logger log = LoggerFactory.getLogger(ProgressCallback.class);

        default void onStart(String url, String saveFilePath, String definition) {
            log.info("下载录制已开始! 【{}】{} >>> {}", definition, url, saveFilePath);
        }

        default void onComplete(String saveFilePath, long totalBytes, long totalDurationMS) {
            log.info("下载录制已结束! 用时:{},大小:{},位置:{}", TimeUtil.formatMSToCn((int) totalDurationMS), FileUtil.fileSizeStr(totalBytes), saveFilePath);
        }

        /**
         * 分段录制中，一个非末尾分段写完并关闭时回调（最后一段仍走 onComplete）
         */
        default void onSegment(String saveFilePath, long totalBytes, long totalDurationMS) {
            log.info("录制分段完成! 用时:{},大小:{},位置:{}", TimeUtil.formatMSToCn((int) totalDurationMS), FileUtil.fileSizeStr(totalBytes), saveFilePath);
        }

        default void onError(Throwable throwable, String saveFilePath) {
            log.error("下载录制发生异常! {}", ThrowableUtil.getAllCauseMessage(throwable), throwable);
        }
    }
}
