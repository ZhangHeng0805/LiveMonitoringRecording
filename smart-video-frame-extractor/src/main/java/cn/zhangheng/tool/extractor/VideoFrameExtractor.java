package cn.zhangheng.tool.extractor;

import cn.zhangheng.tool.bean.ExtractResult;
import cn.zhangheng.tool.bean.FrameCandidate;
import cn.zhangheng.tool.bean.FrameMetrics;
import cn.zhangheng.tool.bean.MediaInfo;
import cn.zhangheng.tool.config.FrameExtractConfig;
import cn.zhangheng.tool.ffmpeg.FFmpegFrameGrabber;
import cn.zhangheng.tool.ffmpeg.FFmpegMediaInfo;
import cn.zhangheng.tool.ffmpeg.FFmpegSampler;
import cn.hutool.core.io.FileUtil;
import lombok.Getter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 从直播录像 / 普通视频里提取"清晰、完整、精彩"的画面。
 * <p>
 * 整体是两遍式流水线：
 * <pre>
 * ① 分析遍：ffmpeg 按间隔（或只解关键帧）抽小尺寸图 → 多线程算指标 → 按镜头+分数选帧
 * ② 输出遍：只对入选的几十个时间点，用 -ss 精确回抽原始分辨率帧
 * </pre>
 * 这样既避免了"解码整段 4K 视频算分数"的耗时，又保证最终输出是原始分辨率、
 * 无缩放、无裁切的完整画面。
 * <p>
 * 与旧实现的关键差别：
 * <ul>
 *     <li>清晰度（拉普拉斯方差）真正参与打分，不再是"亮度 + 有没有人脸"；</li>
 *     <li>人脸只是加分项，没人脸的游戏/风景直播同样能出图；</li>
 *     <li>每帧时间点来自 ffmpeg showinfo 的 pts_time，回抽不会错位；</li>
 *     <li>按镜头保底 + 时间间隔 + dHash 去重，输出不重复且覆盖全片；</li>
 *     <li>所有像素统计走 OpenCV 原生算子，单帧从几十毫秒降到毫秒级。</li>
 * </ul>
 *
 * @author: ZhangHeng
 * @version: 2.0
 */
public class VideoFrameExtractor {

    private static final Logger log = LoggerFactory.getLogger(VideoFrameExtractor.class);

    /** 分析帧总量上限，防止超长视频把内存/耗时撑爆 */
    private static final int ANALYSIS_FRAME_BUDGET = 4000;

    private final String videoPath;
    private final File tempDir;
    private final File resultDir;

    @Getter
    private FrameExtractConfig config = new FrameExtractConfig();

    @Getter
    private ExtractResult result = new ExtractResult();

    private volatile boolean stopped;

    public VideoFrameExtractor(String videoPath, String tempDir, String resultDir) {
        this.videoPath = videoPath;
        this.tempDir = new File(tempDir == null || tempDir.isEmpty() ? "video_temp_frames" : tempDir);
        this.resultDir = new File(resultDir == null || resultDir.isEmpty() ? "video_high_quality_frames" : resultDir);
    }

    public VideoFrameExtractor setConfig(FrameExtractConfig config) {
        if (config != null) {
            this.config = config;
        }
        return this;
    }

    /**
     * 兼容旧调用：设置采样间隔（秒）。
     */
    public VideoFrameExtractor setFrameStepSecond(int second) {
        config.setSampleIntervalSeconds(Math.max(1, second));
        return this;
    }

    public VideoFrameExtractor setMaxFrames(int maxFrames) {
        config.setMaxFrames(Math.max(1, maxFrames));
        return this;
    }

    /** 中断提取，已完成的输出文件会保留 */
    public void stop() {
        stopped = true;
    }

    /**
     * 执行提取。
     */
    public ExtractResult run() throws Exception {
        long startAt = System.currentTimeMillis();
        File video = new File(videoPath);
        if (!video.isFile()) {
            throw new IOException("视频文件不存在: " + videoPath);
        }
        FileUtil.mkdir(tempDir);
        FileUtil.mkdir(resultDir);

        result.setVideoPath(videoPath);
        result.setResultDir(resultDir.getAbsolutePath());

        // ---------- 探测基础信息 ----------
        MediaInfo info = probe(video);
        long durationMs = info == null ? 0 : info.getDurationMs();
        result.setDurationMs(durationMs);
        if (info != null) {
            result.setWidth(info.getWidth());
            result.setHeight(info.getHeight());
        }

        FrameExtractConfig.Sampling mode = config.resolveSampling(durationMs);
        double interval = config.resolveIntervalSeconds(durationMs);
        // 极长视频自动放大采样间隔，保证分析量可控
        if (mode == FrameExtractConfig.Sampling.FPS && durationMs > 0) {
            double total = durationMs / 1000.0;
            if (total / interval > ANALYSIS_FRAME_BUDGET) {
                interval = total / ANALYSIS_FRAME_BUDGET;
            }
        }
        result.setIntervalSeconds(interval);
        result.setSamplingMode(mode + (config.getSampling() == FrameExtractConfig.Sampling.AUTO ? "(自动)" : ""));

        log.info("开始提取: {} | 时长 {}s | 模式 {} | 间隔 {}s | 目标 {} 张",
                video.getName(), durationMs / 1000, mode, String.format("%.2f", interval), config.getMaxFrames());

        // ---------- ① 分析遍：抽小图 ----------
        File analysisDir = new File(tempDir, "analysis_" + System.currentTimeMillis());
        FileUtil.mkdir(analysisDir);
        List<Double> times;
        try {
            FFmpegSampler sampler = new FFmpegSampler(config.getFfmpegPath());
            times = sampler.sample(video.getAbsolutePath(), analysisDir, interval,
                    config.getAnalysisWidth(), 4, mode, ANALYSIS_FRAME_BUDGET);
        } catch (Exception e) {
            FileUtil.del(analysisDir);
            throw new IOException("抽帧失败: " + e.getMessage(), e);
        }

        File[] rawFiles = analysisDir.listFiles((dir, name) -> name.startsWith("raw_") && name.endsWith(".jpg"));
        if (rawFiles == null || rawFiles.length == 0) {
            FileUtil.del(analysisDir);
            throw new IOException("未抽到任何分析帧，请检查 ffmpeg 是否可用");
        }
        Arrays.sort(rawFiles, Comparator.comparing(File::getName));

        // 时间点与文件按顺序一一对应；showinfo 没解析到时退回按间隔推算
        int count = rawFiles.length;
        if (times.size() != count) {
            log.warn("showinfo 时间点数({})与抽帧数({})不一致，按间隔推算时间点", times.size(), count);
            times = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                times.add(i * interval);
            }
        }

        // ---------- ② 多线程打分 ----------
        List<FrameCandidate> candidates = analyze(rawFiles, times);
        if (stopped) {
            FileUtil.del(analysisDir);
            log.warn("提取被中断");
            return result;
        }
        result.setSampledCount(candidates.size());
        log.info("分析帧时间范围: {} ~ {}（共 {} 帧）",
                candidates.get(0).timeLabel(), candidates.get(candidates.size() - 1).timeLabel(), candidates.size());

        int valid = 0;
        for (FrameCandidate c : candidates) {
            if (c.getMetrics().getRejectReason() == null) {
                valid++;
            }
        }
        result.setValidCount(valid);
        log.info("分析完成: 采样 {} 帧，通过质量门槛 {} 帧", candidates.size(), valid);

        // ---------- ③ 选帧 ----------
        ScoreCalculator.fill(candidates, config);
        List<FrameCandidate> selected = FrameSelector.select(candidates, config);
        result.setShotCount(candidates.isEmpty() ? 0 : candidates.get(candidates.size() - 1).getShotIndex() + 1);
        if (selected.isEmpty()) {
            FileUtil.del(analysisDir);
            log.warn("没有选出任何画面");
            return result;
        }

        // ---------- ④ 输出遍：回抽原始分辨率 ----------
        saveOriginalFrames(video, selected);
        for (FrameCandidate c : selected) {
            if (c.getSavedPath() != null) {
                result.addFrame(c);
            }
        }
        result.setSavedCount(result.getFrames().size());

        if (config.isWriteReport()) {
            result.setReportPath(ReportWriter.write(result, resultDir));
        }
        if (!config.isKeepTemp()) {
            FileUtil.del(analysisDir);
        }
        result.setElapsedMs(System.currentTimeMillis() - startAt);
        log.info("提取结束: 输出 {} 张，耗时 {}s，目录 {}",
                result.getSavedCount(), result.getElapsedMs() / 1000, resultDir.getAbsolutePath());
        return result;
    }

    /**
     * 探测视频信息，失败不阻断流程（只影响采样间隔的自动推算）。
     */
    private MediaInfo probe(File video) {
        try {
            return new FFmpegMediaInfo(config.getFfmpegPath()).getInfo(video.getAbsolutePath());
        } catch (Exception e) {
            log.warn("视频信息探测失败，按默认参数继续: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 多线程读图打分，结果顺序与输入一致。
     */
    private List<FrameCandidate> analyze(File[] files, List<Double> times) throws Exception {
        List<FrameCandidate> list = new ArrayList<>(files.length);
        int threads = config.resolveThreads();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        FrameAnalyzer analyzer = new FrameAnalyzer(config);
        try {
            List<Future<FrameAnalyzer.FrameAnalysis>> futures = new ArrayList<>(files.length);
            for (File file : files) {
                futures.add(pool.submit((Callable<FrameAnalyzer.FrameAnalysis>) () -> analyzer.analyze(file)));
            }
            for (int i = 0; i < files.length; i++) {
                FrameAnalyzer.FrameAnalysis analysis = futures.get(i).get();
                FrameCandidate candidate = new FrameCandidate();
                candidate.setIndex(i + 1);
                candidate.setTimeMs(Math.round(times.get(i) * 1000));
                candidate.setAnalysisPath(files[i].toPath());
                candidate.setMetrics(analysis.metrics);
                candidate.setHash(analysis.hash);
                candidate.setThumbnail(analysis.thumbnail);
                candidate.setHistogram(analysis.histogram);
                list.add(candidate);
            }
        } finally {
            pool.shutdownNow();
            analyzer.close();
        }
        return list;
    }

    /**
     * 对入选帧逐个精确定位回抽原图，命名带时间点和分数，便于人工筛查。
     */
    private void saveOriginalFrames(File video, List<FrameCandidate> selected) {
        // 先按时间顺序把文件名分配好，再并发回抽，保证序号与时间轴一致
        List<File> outputs = new ArrayList<>(selected.size());
        for (int i = 0; i < selected.size(); i++) {
            FrameCandidate c = selected.get(i);
            String label = c.timeLabel().replace(':', '-').replace('.', '_');
            String name = String.format("frame_%04d_%s_score_%.1f.jpg", i + 1, label, c.getMetrics().getScore());
            outputs.add(new File(resultDir, name));
        }

        ExecutorService pool = Executors.newFixedThreadPool(Math.min(3, selected.size()));
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < selected.size(); i++) {
                FrameCandidate c = selected.get(i);
                File out = outputs.get(i);
                futures.add(pool.submit(() -> {
                    try {
                        FFmpegFrameGrabber grabber = new FFmpegFrameGrabber(config.getFfmpegPath());
                        if (grabber.grab(video.getAbsolutePath(), c.getTimeMs() / 1000.0, out, config.getJpegQuality())) {
                            c.setSavedPath(out.toPath());
                        } else {
                            log.warn("回抽失败: {} @ {}", video.getName(), c.timeLabel());
                        }
                    } catch (Exception e) {
                        log.warn("回抽异常: {} @ {} -> {}", video.getName(), c.timeLabel(), e.getMessage());
                    }
                }));
            }
            for (Future<?> f : futures) {
                try {
                    f.get(120, TimeUnit.SECONDS);
                } catch (Exception e) {
                    log.warn("回抽任务超时或失败: {}", e.getMessage());
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
