package cn.zhangheng.record.record;


import com.zhangheng.file.FileUtil;
import com.zhangheng.util.ThrowableUtil;
import com.zhangheng.util.TimeUtil;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLConnection;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.file.Paths;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/05/15 星期四 22:43
 * @version: 1.1
 * @description: Java 录制 FLV 直播流，按文件大小自动分段
 * <p>
 * 相比旧版的改动：
 * <ul>
 *     <li>去掉「读线程 + 写线程 + 两个缓冲队列」的异步模型，改成单线程顺序读写：
 *         512KB 缓冲 + 操作系统写缓存足够平滑网络抖动，少一层队列/线程反而更稳、更好排查；</li>
 *     <li>按 15GB 分段：在 FLV tag 边界、且从关键帧开始切，新分段自动补 FLV 头 + AVC/AAC 序列头，
 *         每个分段都能单独播放/转码，不再依赖 stop→restart；</li>
 *     <li>修掉 fd.sync() 用「字节数取模」判断导致几乎不落盘的问题，改为每 5 秒定时 sync；</li>
 *     <li>stop() 主动关闭输入流，网络读阻塞时也能立刻退出，不用等 30 秒读超时；</li>
 *     <li>分段完成立即上报 recorderSegment，交给上层转码/入库，不必等整场直播结束。</li>
 * </ul>
 */
public class FlvStreamRecorder extends Recorder {
    private static final int BufferSize = 512 * 1024;
    /** 每 5 秒把缓冲刷到磁盘并 fsync 一次，异常掉电最多丢 5 秒 */
    private static final long SYNC_INTERVAL_MS = 5_000L;
    /** 15GB 分段；可用 -Dlmr.record.segmentSizeBytes=... 覆盖（测试用小值） */
    private static final long DEFAULT_SEGMENT_SIZE_BYTES = 15L * 1024 * 1024 * 1024;
    private static final long SEGMENT_SIZE_BYTES =
            Long.getLong("lmr.record.segmentSizeBytes", DEFAULT_SEGMENT_SIZE_BYTES);

    private final AtomicLong totalBytes = new AtomicLong(0);

    /** 当前网络流/连接，stop() 时主动关闭以打断阻塞读 */
    private volatile ReadableByteChannel activeChannel;
    private volatile URLConnection activeConnection;
    /** 当前分段写入器，供进度/最后一段路径查询 */
    private volatile FlvSegmentWriter segmentWriter;

    static {
        System.setProperty("http.keepAlive", "true");
        System.setProperty("http.maxConnections", "20");
        System.setProperty("sun.net.client.defaultReadTimeout", "60000");
    }

    public FlvStreamRecorder(String downloadUrl, String saveFilePath, String definition) {
        super(downloadUrl, saveFilePath, definition);
    }


    public void start() {
        try {
            run(false);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * 停止录制：先置运行标记，再关闭网络流。
     * 只置标记的话，worker 可能卡在 read() 里直到 30 秒读超时，停止接口会被拖住。
     */
    @Override
    public void stop(boolean force) {
        super.stop(force);
        closeActiveStream();
    }

    private void closeActiveStream() {
        ReadableByteChannel channel = activeChannel;
        if (channel != null) {
            try {
                channel.close();
            } catch (IOException ignored) {
            }
        }
        URLConnection connection = activeConnection;
        if (connection instanceof HttpURLConnection) {
            try {
                ((HttpURLConnection) connection).disconnect();
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    public long getTimeMs() {
        Long begin = startTime;
        if (begin == null) {
            return 0L;
        }
        if (endTime != null) {
            return endTime - begin;
        }
        return System.currentTimeMillis() - begin;
    }

    @Override
    public long getDownloadSize() {
        return totalBytes.get();
    }

    /** 本录制器自己按 15GB 切分，上层不要再按累计大小停录 */
    @Override
    public long getSegmentLimitBytes() {
        return SEGMENT_SIZE_BYTES;
    }

    @Override
    public String getCurrentFilePath() {
        FlvSegmentWriter writer = segmentWriter;
        return writer == null ? super.getCurrentFilePath() : writer.getCurrentPath();
    }

    @Override
    public long getCurrentSegmentBytes() {
        FlvSegmentWriter writer = segmentWriter;
        return writer == null ? getDownloadSize() : writer.getCurrentSegmentBytes();
    }

    @Override
    public long getCurrentSegmentDurationMs() {
        FlvSegmentWriter writer = segmentWriter;
        return writer == null ? getTimeMs() : writer.getCurrentSegmentDurationMs();
    }

    @Override
    public String getProgressMsg() {
        // 刚开录时还没有字节、没有时长，负数/null 一律按 0 展示，避免界面出现「-1毫秒」「-1.0 B」
        long totalMS = Math.max(0L, getTimeMs());
        long size = Math.max(0L, getDownloadSize());
        String msg = "已录制: "
                + TimeUtil.formatMSToCn((int) totalMS)
                + " / " + FileUtil.fileSizeStr(size)
                + " / " + FlvStreamRecorder.getBitrate(size, totalMS) + " kbps";
        FlvSegmentWriter writer = segmentWriter;
        if (writer != null && writer.getSegmentIndex() > 1) {
            msg += " / 第" + writer.getSegmentIndex() + "段";
        }
        return msg;
    }

    @Override
    public void download() throws Exception {
        recordFlvStream(getDownloadUrl(), getSaveFilePath());
    }


    /**
     * 录制 FLV 直播流到本地文件（按大小自动分段）
     *
     * @param streamUrl  FLV 直播流地址
     * @param outputFile 第一段的输出文件路径，后续分段自动命名为 xxx-part2.flv、xxx-part3.flv
     * @throws IOException 当发生 IO 错误时抛出
     */
    private void recordFlvStream(String streamUrl, String outputFile) throws IOException {
        URL url = new URL(streamUrl);
        URLConnection conn = url.openConnection();
        conn.setConnectTimeout(60000);
        conn.setReadTimeout(30000);
        if (room != null && room.getRecordRequestHead() != null) {
            for (Map.Entry<String, String> entry : room.getRecordRequestHead().entrySet()) {
                conn.setRequestProperty(entry.getKey(), entry.getValue());
            }
        }
        activeConnection = conn;

        ReadableByteChannel inChannel = null;
        FlvSegmentWriter writer = null;
        try {
            inChannel = Channels.newChannel(conn.getInputStream());
            activeChannel = inChannel;
            writer = new FlvSegmentWriter(Paths.get(outputFile), SEGMENT_SIZE_BYTES, this::onSegmentCompleted);
            segmentWriter = writer;

            ByteBuffer buffer = ByteBuffer.allocate(BufferSize);
            long lastSync = System.currentTimeMillis();
            while (isRunning.get()) {
                buffer.clear();
                int bytesRead = inChannel.read(buffer);
                if (bytesRead < 0) {
                    break; // 流结束（主播下播/CDN 断流）
                }
                if (bytesRead == 0) {
                    continue;
                }
                writer.write(buffer.array(), 0, bytesRead);
                totalBytes.set(writer.getTotalBytes());

                long now = System.currentTimeMillis();
                if (now - lastSync >= SYNC_INTERVAL_MS) {
                    writer.sync();
                    lastSync = now;
                }
            }
        } catch (IOException e) {
            // stop() 会主动关闭输入流，此时 read 抛异常属于正常停止，不再上报告警
            if (isRunning.get()) {
                throw e;
            }
            log.info("录制流已关闭（停止录制）：{}", e.getMessage());
        } finally {
            activeChannel = null;
            activeConnection = null;
            if (writer != null) {
                try {
                    writer.finish();
                } catch (IOException e) {
                    log.error("关闭分段写入器失败：{}", ThrowableUtil.getAllCauseMessage(e));
                }
                totalBytes.set(writer.getTotalBytes());
            }
            if (inChannel != null) {
                try {
                    inChannel.close();
                } catch (IOException ignored) {
                }
            }
            if (conn instanceof HttpURLConnection) {
                try {
                    ((HttpURLConnection) conn).disconnect();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void onSegmentCompleted(String path, long bytes, long durationMs) {
        if (progressCallback != null) {
            progressCallback.onSegment(path, bytes, durationMs);
        }
    }


    /**
     * 计算码率kbps
     *
     * @param bytesReceived
     * @param durationMS
     * @return
     */
    public static long getBitrate(long bytesReceived, long durationMS) {
        // 时长为 0 时除法会得到 Infinity（强转 long 变成超大正数），这里直接给 0
        if (bytesReceived <= 0 || durationMS <= 0) {
            return 0L;
        }
        return (long) ((bytesReceived * 8) / ((durationMS / 1000.0) * 1024));
    }

    // 示例用法
    public static void main(String[] args) {
        String flvUrl = "https://pull-flv-l26.douyincdn.com/stage/stream-7510992371950078760_or4.flv?arch_hrchy=h1&exp_hrchy=h1&expire=6845c418&major_anchor_level=common&sign=a3f11bfb3a0f7da42112bc72bf92c2ef&t_id=037-20250602011047DE5DAE6B3E4CC10A3E24-rqU2Dx&unique_id=stream-7510992371950078760_139_flv_or4&abr_pts=-800";
        String outputPath = TimeUtil.getNowUnix() + ".flv";

        try {
            System.out.println("开始录制FLV流...");
            Recorder flvStreamRecorder = new FlvStreamRecorder(flvUrl, outputPath, "原画");
            flvStreamRecorder.setTimeoutSeconds(60);
            flvStreamRecorder.setProgressCallback(new Recorder.ProgressCallback() {
            });
            flvStreamRecorder.run(false);
        } catch (Exception e) {
            System.err.println("录制过程中出错: " + e.getMessage());
            e.printStackTrace();
        }
    }
}
