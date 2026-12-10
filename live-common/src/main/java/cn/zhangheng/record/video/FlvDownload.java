package cn.zhangheng.record.video;

import cn.zhangheng.record.bean.Constant;
import cn.zhangheng.record.util.LogUtil;
import cn.zhangheng.record.video.ffmpeg.FFmpegProgress;
import cn.zhangheng.record.video.ffmpeg.FFmpegService;
import com.zhangheng.util.ThrowableUtil;
import lombok.Getter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/06/01 星期日 14:15
 * @version: 1.0
 * @description: FLV视频下载
 */
public class FlvDownload extends FFmpegService {
    /**
     * 正在下载的实例：JVM 关闭时统一清理。
     * 之前每个实例在构造器里注册一个关闭钩子，录制反复重开/切画质/分段时钩子会一直累积，
     * 既泄漏实例引用，退出时也会对已经结束的下载器重复 stop。这里改成全局唯一钩子 + 运行中集合。
     */
    private static final Set<FlvDownload> RUNNING_DOWNLOADS = ConcurrentHashMap.newKeySet();

    static {
        try {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                for (FlvDownload download : RUNNING_DOWNLOADS) {
                    try {
                        if (download.isRunning()) {
                            download.log.debug("程序关闭，自动关闭FFmpeg下载");
                            download.stop(true);
                        }
                    } catch (Throwable ignored) {
                        // 退出阶段任何异常都不应阻断其它下载器收尾
                    }
                }
            }, "flv-download-shutdown"));
        } catch (IllegalStateException ignored) {
            // JVM 已在关闭流程中（例如单元测试/重复加载），忽略即可
        }
    }

    private LogUtil logUtil = null;
    @Getter
    private final FFmpegProgress ffmpegProgress = new FFmpegProgress();

    public FlvDownload() {
        this(Constant.FFmpegExePath);
    }

    public FlvDownload(String ffmpegPath) {
        super(ffmpegPath);
    }

    public void download(String url, String file, Map<String, String> headers) {
        if (logUtil == null) {
            String parent = Paths.get(Paths.get(file).toFile().getAbsolutePath()).getParent().toString();
            try {
                logUtil = new LogUtil(Paths.get(parent, "视频下载.log").toString());
            } catch (IOException e) {
                log.error("视频下载日志生成失败" + ThrowableUtil.getAllCauseMessage(e));
            }
        }
        RUNNING_DOWNLOADS.add(this);
        try {
            List<String> commands = new ArrayList<>();
            List<String> baseList = Arrays.asList(
                    "-y",
//                "-re",
//                "-reconnect_at_eof", "1",
//                    "-reconnect", "1",
//                    "-reconnect_streamed", "1",
//                    "-reconnect_max", "10",
//                    "-reconnect_delay_max", "5",
//                    "-timeout", "5000000",  // 单位微秒，5秒后未建立连接则超时
//                    "-err_detect", "ignore_err", // 忽略部分编码错误
//                    "-fflags", "+igndts+genpts+nobuffer", //关键调整
//                    "-fflags", "+igndts +discardcorrupt", // 忽略错误时间戳，丢弃损坏帧
//                    "-fflags", "+igndts+genpts",  // 忽略错误时间戳，生成连续新时间戳
                    "-fflags", "+genpts+igndts+flush_packets",
//                    "-max_delay", "2000000", // 最大延迟3000ms，给足时间等待乱序帧
//                    "-vsync", "vfr", // 可变帧率,控制同步方式
//                    "-f", "flv",
                    "-probesize", "100M",
                    "-rw_timeout", "15000000",
                    "-i", "\"" + url + "\"",
//                    "-bsf:v","h264_mp4toannexb",
                    "-c:v", "copy",
                    "-c:a", "copy",
                    file
            );
            if (headers != null && !headers.isEmpty()) {
                List<String> headerList = buildHeaderList(headers);
                if (!headerList.isEmpty()) {
                    commands.add("-headers");
                    String join = String.join("\r\n", headerList);
                    commands.add("\"" + join + "\r\n\"");
                }
            }
            commands.addAll(baseList);
            int exitCode = run(commands);
            checkExitCode(exitCode, file);
        } catch (InterruptedException e) {
            log.error("视频下载失败: {}", ThrowableUtil.getAllCauseMessage(e));
        } catch (IOException e) {
            throw new RuntimeException(e);
        } finally {
            RUNNING_DOWNLOADS.remove(this);
            if (logUtil != null) {
                logUtil.log("下载结束！" + file);
                logUtil.log(ffmpegProgress.toString());
                logUtil.close();
            }
        }
    }

    /**
     * FFmpeg 退出码校验：
     * 之前完全不看退出码，403、磁盘写满、取流失败都会被当成“正常录完”，文件被当作成功记录。
     * 这里只把“一个字节都没写出来”的非零退出版本判为失败（启动即失败），
     * 已经录到数据的非零退出（常见于主播下播、连接被重置）记录告警后按本段正常结束处理：
     * Recorder 收尾时会照常登记文件，若房间仍在直播则由上层自动重新开录。
     */
    private void checkExitCode(int exitCode, String file) {
        if (logUtil != null) {
            logUtil.log("FFmpeg 退出码：" + exitCode + (isStopRequested() ? "（主动停止）" : ""));
        }
        if (exitCode == 0 || isStopRequested()) {
            return;
        }
        long size = 0L;
        try {
            if (Files.exists(Paths.get(file))) {
                size = Files.size(Paths.get(file));
            }
        } catch (IOException ignored) {
        }
        if (size <= 0) {
            throw new RuntimeException("FFmpeg 异常退出(exitCode=" + exitCode + ")，未写入任何数据：" + file);
        }
        log.warn("FFmpeg 非正常退出(exitCode={})，已写入 {} 字节，按本段录制正常结束处理：{}", exitCode, size, file);
    }

    /**
     * 组装 FFmpeg 的 -headers。
     * Cookie 过长或带换行会直接导致请求头解析失败，所以这里做长度和字符清洗，
     * 并给整组请求头留出上限，优先保留 UA、Referer、Origin。
     */
    private List<String> buildHeaderList(Map<String, String> headers) {
        final int maxHeaderLine = 4096;
        final int maxTotal = 3800;
        List<Map.Entry<String, String>> entries = new ArrayList<>(headers.entrySet());
        entries.sort((a, b) -> Integer.compare(headerPriority(a.getKey()), headerPriority(b.getKey())));

        List<String> result = new ArrayList<>();
        int total = 0;
        for (Map.Entry<String, String> entry : entries) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (key == null || value == null) continue;
            if ("Cookie".equalsIgnoreCase(key) && value.length() > 4000) continue;
            value = value.replace("\r", "").replace("\n", "").trim();
            if (value.isEmpty()) continue;
            String line = key + ": " + value;
            if (line.length() > maxHeaderLine) continue;
            if (total + line.length() + 2 > maxTotal) continue;
            result.add(line);
            total += line.length() + 2;
        }
        return result;
    }

    private int headerPriority(String key) {
        if ("User-Agent".equalsIgnoreCase(key)) return 0;
        if ("Referer".equalsIgnoreCase(key)) return 1;
        if ("Origin".equalsIgnoreCase(key)) return 2;
        if ("Accept".equalsIgnoreCase(key)) return 3;
        if ("Accept-Language".equalsIgnoreCase(key)) return 4;
        if ("Cookie".equalsIgnoreCase(key)) return 10;
        return 5;
    }

    @Override
    protected void processResult(String logs) {
        if (logs.startsWith("frame=")) {
//            System.out.println(logs);
            ffmpegProgress.parse(logs);
        } else {
            if (logUtil != null) logUtil.highLog(logs);
        }
    }

}
