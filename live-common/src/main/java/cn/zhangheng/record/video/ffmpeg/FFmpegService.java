package cn.zhangheng.record.video.ffmpeg;

import com.zhangheng.util.TimeUtil;
import lombok.Getter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/06/01 星期日 12:06
 * @version: 1.0
 * @description: FFmpeg抽象类
 */
public abstract class FFmpegService {
    protected final Logger log = LoggerFactory.getLogger(getClass());
    protected Process process;
    @Getter
    private volatile boolean isRunning;
    /** 是否由 stop() 主动结束：用于区分“用户/程序主动停止”和“ffmpeg 自己异常退出” */
    @Getter
    private volatile boolean stopRequested;
    protected final String ffmpegExePath;
    private final List<String> commands;

    public FFmpegService(String ffmpegExePath) {
        this(ffmpegExePath, false);
    }

    public FFmpegService(String ffmpegExePath, boolean isAutoClose) {
        if (!Files.exists(Paths.get(ffmpegExePath))) {
            throw new IllegalArgumentException("未找到" + ffmpegExePath + "(Not Found ffmpeg.exe)");
        }
        this.ffmpegExePath = ffmpegExePath;
        commands = new ArrayList<>();
        commands.add(this.ffmpegExePath);
        if (isAutoClose) {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                stop(true);
            }));
        }
    }


    public int run(List<String> command) throws IOException, InterruptedException {
        try {
            isRunning = true;
            commands.addAll(command);
            ProcessBuilder pb = new ProcessBuilder(commands);
            String ffmpegCommand = "ffmpeg command: " + String.join(" ", pb.command());
            log.info(ffmpegCommand);
            processResult(TimeUtil.getNowTime() + " - " + ffmpegCommand);
            // 捕获命令输出
            pb.redirectErrorStream(true);
            process = pb.start();
            processResult(process);
            // 1 秒粒度等待：外部 stop() 会把 isRunning 置 false 并销毁进程，
            // 这里能立刻感知并退出，不会因为 ffmpeg 僵死而永久悬挂在 waitFor 上
            try {
                while (!process.waitFor(1, TimeUnit.SECONDS)) {
                    if (!isRunning) {
                        process.destroy();
                        if (!process.waitFor(5, TimeUnit.SECONDS)) {
                            process.destroyForcibly();
                        }
                        log.warn("收到停止信号，ffmpeg进程已终止");
                        break;
                    }
                }
            } catch (InterruptedException e) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
                throw e;
            }
            try {
                return process.exitValue();
            } catch (IllegalThreadStateException e) {
                return -1;
            }
        } finally {
            isRunning = false;
        }
    }

    public void stop(boolean force) {
        stopRequested = true;
        isRunning = false;
        if (process != null && process.isAlive()) {
            if (force) {
                process.destroyForcibly();
            } else {
                process.destroy();
            }
            try {
                if (!process.waitFor(5, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                }
            } catch (InterruptedException e) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
            }
        }
    }


    /**
     * 输出每行日志结果
     *
     * @param logs
     */
    protected abstract void processResult(String logs);

    private void processResult(Process process) throws IOException {
        // 读取输出信息
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                processResult(line);
            }
        }
    }


}
