package cn.zhangheng.lmr.service;

import cn.hutool.core.date.DateUtil;
import cn.hutool.core.util.StrUtil;
import cn.zhangheng.common.setting.ConfigKit;
import cn.zhangheng.lmr.FileModeMain;
import cn.zhangheng.lmr.Main;
import cn.zhangheng.lmr.bean.RoomFileModel;
import cn.zhangheng.record.bean.Constant;
import cn.zhangheng.record.bean.Setting;
import cn.zhangheng.record.bean.enums.RecordQuality;
import cn.zhangheng.record.okhttp.OkHttpFactory;
import cn.zhangheng.record.record.Recorder;
import com.zhangheng.util.ThrowableUtil;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 本机带宽测速：在运行录制程序的这台电脑上，用多条并发连接从公网镜像下载大文件，
 * 用实测下行速度反推「每路录制能拿到多少带宽」，据此推荐录制画质。
 * <p>
 * 为什么不拿直播间 CDN 流来测：直播流是实时推流，CDN 只会按直播码率匀速吐数据，
 * 拉得再快也只有那一档码率（约等于当前清晰度），测出来的是「这条流的实时速度」，
 * 不是本机可用带宽上限，会把千兆宽带误判成「最低画质」。
 * <p>
 * 因此测速只走静态大文件（支持 Range，可多连接分段下载），单连接受 TCP 窗口 / 单机限速影响，
 * 所以默认开 4 条连接、尽量分散到不同镜像站，取汇总速度。
 *
 * @author: ZhangHeng
 */
@Slf4j
public final class NetSpeedTestService {

    /**
     * 内置测速源：都是 40MB 左右的静态文件，支持 Range 分段下载。
     * 优先国内镜像（腾讯云 / 华为云 / 南大 / 阿里云），Cloudflare 兜底。
     */
    private static final String[] DEFAULT_URLS = {
            "https://mirrors.cloud.tencent.com/ubuntu/ls-lR.gz",
            "https://mirrors.huaweicloud.com/ubuntu/ls-lR.gz",
            "https://mirrors.nju.edu.cn/ubuntu/ls-lR.gz",
            "https://mirrors.aliyun.com/ubuntu/ls-lR.gz",
            "https://speed.cloudflare.com/__down?bytes=50000000"
    };

    /** 单连接有效样本：低于这个量说明这条连接没跑起来，不计入汇总 */
    private static final long MIN_CONN_BYTES = 256L * 1024;
    /** 单条连接最长持续采样时间：够预估速度即可，不必把配额下满 */
    private static final long SAMPLE_WINDOW_MS = 6000L;
    /** 带宽余量系数：只按 80% 估算，剩下留给页面刷新、弹幕连接等其它流量 */
    private static final double HEADROOM = 0.8;
    /** 单条连接默认下载量（字节），可被 server.speedTest.bytes 覆盖 */
    private static final long DEFAULT_CONN_BYTES = 10_000_000L;

    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    private static final AtomicInteger THREAD_SEQ = new AtomicInteger(0);
    /** 最近一次测速结果（不含 running 字段），程序运行期间有效 */
    private static volatile Map<String, Object> lastResult;

    private NetSpeedTestService() {
    }

    /**
     * 上次测速结果快照，供组件徽标轮询；从没测过时只有 tested=false
     */
    public static Map<String, Object> statusSnapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> last = lastResult;
        if (last != null) {
            out.putAll(last);
        }
        out.put("tested", last != null);
        out.put("running", RUNNING.get());
        return out;
    }

    /**
     * 执行一次测速。同一时刻只允许一个测速在跑，重复调用直接返回「测速中」。
     *
     * @return 结果快照，success 为 false 时 message 是失败原因
     */
    public static Map<String, Object> run() {
        if (!RUNNING.compareAndSet(false, true)) {
            Map<String, Object> busy = statusSnapshot();
            busy.put("success", false);
            busy.put("message", "上一次测速还没结束，请稍后再试");
            return busy;
        }
        try {
            Map<String, Object> result = doRun();
            if (Boolean.TRUE.equals(result.get("success"))) {
                lastResult = new LinkedHashMap<>(result);
            }
            return result;
        } catch (Throwable e) {
            log.warn("带宽测速失败：{}", ThrowableUtil.getAllCauseMessage(e));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", false);
            out.put("tested", lastResult != null);
            out.put("running", false);
            out.put("message", "测速失败：" + ThrowableUtil.getAllCauseMessage(e));
            return out;
        } finally {
            RUNNING.set(false);
        }
    }

    private static Map<String, Object> doRun() {
        Setting setting = ConfigKit.get(Setting.class);
        int threads = Math.max(1, Math.min(8, setting.getSpeedTestThreads()));
        long perConnBytes = setting.getSpeedTestBytes() > 0
                ? setting.getSpeedTestBytes() : DEFAULT_CONN_BYTES;
        perConnBytes = Math.max(1_000_000L, perConnBytes);
        long budgetMs = Math.max(5, setting.getSpeedTestTimeoutSec()) * 1000L;
        long startNanos = System.nanoTime();
        long deadline = System.currentTimeMillis() + budgetMs;
        List<String> urls = resolveUrls(setting);

        Map<String, Object> out = new LinkedHashMap<>();
        if (urls.isEmpty()) {
            out.put("success", false);
            out.put("tested", lastResult != null);
            out.put("running", false);
            out.put("message", "没有可用的测速源，请检查 server.speedTest.urls");
            return out;
        }

        List<String> errors = new ArrayList<>();
        List<Conn> conns = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "speedtest-" + THREAD_SEQ.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        try {
            List<Future<Conn>> futures = new ArrayList<>(threads);
            final long connBytes = perConnBytes;
            for (int i = 0; i < threads; i++) {
                final String url = urls.get(i % urls.size());
                // 同一镜像站被复用时换一段字节区间，避免几条连接抢同一段缓存
                final long offset = (i / urls.size()) * connBytes;
                futures.add(pool.submit(() -> measure(url, offset, connBytes, deadline)));
            }
            for (Future<Conn> future : futures) {
                long remain = deadline - System.currentTimeMillis();
                try {
                    Conn conn = future.get(Math.max(1500L, remain + 3000L), TimeUnit.MILLISECONDS);
                    if (conn == null) continue;
                    if (conn.error != null) {
                        errors.add(conn.host + "：" + conn.error);
                    } else if (conn.bytes < MIN_CONN_BYTES) {
                        errors.add(conn.host + "：样本不足（" + round1(conn.bytes / 1048576.0) + " MB）");
                    } else {
                        conns.add(conn);
                    }
                } catch (Exception e) {
                    errors.add(ThrowableUtil.getAllCauseMessage(e));
                }
            }
        } finally {
            pool.shutdownNow();
        }

        if (conns.isEmpty()) {
            out.put("success", false);
            out.put("tested", lastResult != null);
            out.put("running", false);
            out.put("message", errors.isEmpty() ? "测速源都没有返回数据" : String.join("；", errors));
            return out;
        }

        // 多条连接各自一段带宽，汇总才是这台机器能拿到的下行总量
        double totalMbps = 0;
        long totalBytes = 0;
        long minLatency = Long.MAX_VALUE;
        long maxEndNanos = 0;
        Set<String> hosts = new LinkedHashSet<>();
        for (Conn conn : conns) {
            totalMbps += conn.mbps;
            totalBytes += conn.bytes;
            minLatency = Math.min(minLatency, conn.latencyMs);
            maxEndNanos = Math.max(maxEndNanos, conn.endNanos);
            hosts.add(conn.host);
        }
        if (minLatency == Long.MAX_VALUE) minLatency = 0;

        int concurrency = Math.max(1, countRecordingRooms());
        double perStreamMbps = totalMbps * HEADROOM / concurrency;
        int high = Math.max(1, setting.getSpeedTestHighMbps());
        int middle = Math.max(1, Math.min(high, setting.getSpeedTestMiddleMbps()));
        RecordQuality quality = perStreamMbps >= high ? RecordQuality.HIGH
                : (perStreamMbps >= middle ? RecordQuality.MIDDLE : RecordQuality.LOW);

        out.put("success", true);
        out.put("tested", true);
        out.put("running", false);
        out.put("time", DateUtil.now());
        out.put("mbps", round1(totalMbps));
        out.put("latencyMs", minLatency);
        out.put("sampledMb", round1(totalBytes / 1048576.0));
        out.put("durationMs", Math.max(1L, (maxEndNanos - startNanos) / 1_000_000L));
        out.put("connections", conns.size());
        out.put("threads", threads);
        out.put("source", "公网镜像多连接");
        out.put("host", String.join("、", hosts));
        out.put("concurrency", concurrency);
        out.put("perStreamMbps", round1(perStreamMbps));
        out.put("highMbps", high);
        out.put("middleMbps", middle);
        out.put("recommendation", quality.name());
        out.put("recommendationLabel", quality.getLabel() + "画质");
        boolean notFull = conns.size() < threads;
        out.put("partial", notFull);
        out.put("reason", buildReason(totalMbps, concurrency, perStreamMbps, quality,
                high, middle, conns.size(), notFull));
        log.info("带宽测速完成：{} Mbps（{} 条连接），建议{}", round1(totalMbps), conns.size(),
                quality.getLabel());
        return out;
    }

    private static String buildReason(double mbps, int concurrency, double perStreamMbps,
                                      RecordQuality quality, int highMbps, int middleMbps,
                                      int connections, boolean partial) {
        StringBuilder sb = new StringBuilder();
        sb.append(connections).append(" 条并发连接实测下行 ").append(round1(mbps)).append(" Mbps");
        if (concurrency > 1) {
            sb.append("，当前 ").append(concurrency).append(" 个房间同时录制，留 20% 余量后每路约 ")
                    .append(round1(perStreamMbps)).append(" Mbps");
        } else {
            sb.append("，预留 20% 余量后单路可用 ").append(round1(perStreamMbps)).append(" Mbps");
        }
        if (quality == RecordQuality.HIGH) {
            sb.append("，满足最高画质（≥").append(highMbps).append(" Mbps/路）");
        } else if (quality == RecordQuality.MIDDLE) {
            sb.append("，够中等画质（≥").append(middleMbps)
                    .append(" Mbps/路），再开更多房间可能撑不住最高画质");
        } else {
            sb.append("，只够最低画质（<").append(middleMbps).append(" Mbps/路），建议减少并发房间或换成有线网络");
        }
        if (partial) {
            sb.append("（部分连接未跑满，结果偏保守）");
        }
        return sb.toString();
    }

    /**
     * 测速源：配置优先，留空用内置镜像；只接受 http(s) 地址
     */
    private static List<String> resolveUrls(Setting setting) {
        String configured = setting.getSpeedTestUrls();
        String[] raw = StrUtil.isBlank(configured) ? DEFAULT_URLS : configured.split("[,\\r\\n]+");
        List<String> urls = new ArrayList<>();
        for (String item : raw) {
            String url = StrUtil.trimToEmpty(item);
            if (StrUtil.isBlank(url) || !url.toLowerCase().startsWith("http")) continue;
            if (!urls.contains(url)) urls.add(url);
        }
        return urls;
    }

    /**
     * 单条连接采样：从 offset 开始下载一段数据，记录首字节延迟和传输速度
     */
    private static Conn measure(String url, long offset, long maxBytes, long deadline) {
        long startNanos = System.nanoTime();
        Conn conn = new Conn();
        conn.host = hostOf(url);
        try {
            Response response = execute(url, offset, maxBytes);
            // 416：区间超出文件尾（文件变小或连接数配多了），退回从 0 开始
            if (response.code() == 416) {
                response.close();
                response = execute(url, 0L, maxBytes);
            }
            try (Response res = response) {
                if (!res.isSuccessful() && res.code() != 206) {
                    throw new IOException("HTTP " + res.code());
                }
                ResponseBody body = res.body();
                if (body == null) throw new IOException("响应体为空");
                long firstByteNanos = 0L;
                long total = 0L;
                byte[] buffer = new byte[64 * 1024];
                try (InputStream input = body.byteStream()) {
                    while (true) {
                        int read = input.read(buffer);
                        if (read == -1) break;
                        long now = System.nanoTime();
                        if (firstByteNanos == 0L) firstByteNanos = now;
                        total += read;
                        if (total >= maxBytes) break;
                        if (now - firstByteNanos >= SAMPLE_WINDOW_MS * 1_000_000L) break;
                        if (System.currentTimeMillis() >= deadline) break;
                    }
                }
                long endNanos = System.nanoTime();
                if (total <= 0) throw new IOException("没有读到数据");
                if (firstByteNanos == 0L) firstByteNanos = endNanos;
                // 速度只按「首字节之后」的传输时间算，DNS/握手/首包延迟单独统计
                double seconds = Math.max(0.001, (endNanos - firstByteNanos) / 1_000_000_000.0);
                conn.bytes = total;
                conn.latencyMs = Math.max(0L, (firstByteNanos - startNanos) / 1_000_000L);
                conn.endNanos = endNanos;
                conn.mbps = total * 8.0 / seconds / 1_000_000.0;
                return conn;
            }
        } catch (Exception e) {
            conn.error = ThrowableUtil.getAllCauseMessage(e);
            conn.endNanos = System.nanoTime();
            return conn;
        }
    }

    private static Response execute(String url, long offset, long maxBytes) throws IOException {
        OkHttpClient client = OkHttpFactory.getClient().newBuilder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(12, TimeUnit.SECONDS)
                .callTimeout(0, TimeUnit.SECONDS)
                .build();
        Request request = new Request.Builder()
                .url(url)
                .header("User-Agent", Constant.User_Agent)
                .header("Range", "bytes=" + offset + "-" + (offset + maxBytes - 1))
                .get()
                .build();
        return client.newCall(request).execute();
    }

    /**
     * 正在录制的房间数：多路同时录制会均分带宽，推荐画质时要按路数折算
     */
    private static int countRecordingRooms() {
        int count = 0;
        try {
            for (RoomFileModel model : FileModeMain.getRoomFileMap().values()) {
                try {
                    if (!model.isRunning()) continue;
                    Main main = model.getMain();
                    if (main == null || main.getMonitorMain() == null) continue;
                    Recorder recorder = main.getMonitorMain().getRecorder();
                    if (recorder != null && recorder.isRunning()) count++;
                } catch (Exception ignored) {
                    // 单个房间状态异常不影响计数
                }
            }
        } catch (Exception e) {
            log.debug("统计录制中房间数失败：{}", ThrowableUtil.getAllCauseMessage(e));
        }
        return count;
    }

    private static String hostOf(String url) {
        try {
            String host = java.net.URI.create(url).getHost();
            return host == null ? url : host;
        } catch (Exception e) {
            return url;
        }
    }

    private static double round1(double value) {
        return Math.round(value * 10.0) / 10.0;
    }

    /** 一条连接的采样结果 */
    private static final class Conn {
        private String host;
        private long bytes;
        private long latencyMs;
        private long endNanos;
        private double mbps;
        private String error;
    }
}