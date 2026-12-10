package cn.zhangheng.tool.ffmpeg;

import cn.zhangheng.record.video.ffmpeg.FFmpegService;
import cn.zhangheng.tool.config.FrameExtractConfig;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 分析遍：把小尺寸帧抽到临时目录，并记录每张帧在视频里的真实时间点。
 * <p>
 * 关键点是 showinfo 滤镜：滤镜链里加 showinfo 后，ffmpeg 会为每个输出帧打印
 * <pre>[Parsed_showinfo_2 @ ...] n:  12 pts:  ... pts_time:24.04 ...</pre>
 * 把这些 pts_time 按顺序收集起来，就和输出文件 raw_000013.jpg 一一对应。
 * 这样无论用 fps 采样还是关键帧采样，"第 N 张图"都能精确还原成"视频第几秒"，
 * 最终回抽原图时时间点不会错位——旧实现用 thumbnail 滤镜选帧，帧序和时间轴完全脱钩。
 *
 * @author: ZhangHeng
 * @version: 2.0
 */
public class FFmpegSampler extends FFmpegService {

    private static final Pattern PTS_TIME = Pattern.compile("pts_time:\\s*(-?\\d+(?:\\.\\d+)?)");

    private final List<Double> ptsTimes = Collections.synchronizedList(new ArrayList<>());

    public FFmpegSampler(String ffmpegPath) {
        super(ffmpegPath);
    }

    /**
     * 抽分析帧。
     *
     * @param video      源视频
     * @param outDir     输出目录
     * @param interval   采样间隔（秒）
     * @param width      分析图宽度
     * @param quality    jpg 质量（-q:v）
     * @param mode       FPS / KEYFRAME
     * @param maxFrames  最多抽多少张，<=0 不限制
     * @return 按时间升序的时间点（秒），与 raw_%06d.jpg 顺序一致
     */
    public List<Double> sample(String video, File outDir, double interval, int width, int quality,
                               FrameExtractConfig.Sampling mode, int maxFrames) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        cmd.add("-y");
        cmd.add("-hide_banner");
        cmd.add("-nostdin");
        cmd.add("-loglevel");
        cmd.add("info");

        boolean keyframe = mode == FrameExtractConfig.Sampling.KEYFRAME;
        if (keyframe) {
            // 只解码 I 帧：长直播录像的解码量能降一到两个数量级
            cmd.add("-skip_frame");
            cmd.add("nokey");
        }
        cmd.add("-i");
        cmd.add(video);

        cmd.add("-map");
        cmd.add("0:v:0");
        cmd.add("-an");
        cmd.add("-sn");
        cmd.add("-dn");

        StringBuilder vf = new StringBuilder();
        if (!keyframe) {
            vf.append("fps=1/").append(trimNumber(interval));
            vf.append(',');
        }
        // 只在需要缩小时缩，小视频不放大，避免糊
        vf.append("scale=min(").append(width).append("\\,iw):-2");
        vf.append(",showinfo");
        cmd.add("-vf");
        cmd.add(vf.toString());

        if (maxFrames > 0) {
            cmd.add("-frames:v");
            cmd.add(String.valueOf(maxFrames));
        }
        if (keyframe) {
            // 关键帧时间戳不连续，必须放行可变帧率，否则会被强行重排
            cmd.add("-fps_mode");
            cmd.add("passthrough");
        }
        cmd.add("-q:v");
        cmd.add(String.valueOf(quality));
        cmd.add(new File(outDir, "raw_%06d.jpg").getAbsolutePath());

        int code = run(cmd);
        if (code != 0 && ptsTimes.isEmpty()) {
            throw new IOException("ffmpeg 抽帧失败，退出码 " + code);
        }
        // 保持按输出顺序返回：ffmpeg 按解码顺序写文件，raw_000001.jpg 对应第 0 个时间点
        return new ArrayList<>(ptsTimes);
    }

    private static String trimNumber(double v) {
        if (v == Math.rint(v)) {
            return String.valueOf((long) v);
        }
        return String.valueOf(v);
    }

    @Override
    protected void processResult(String logs) {
        if (logs == null || logs.indexOf("pts_time") < 0) {
            return;
        }
        Matcher m = PTS_TIME.matcher(logs);
        if (m.find()) {
            try {
                ptsTimes.add(Double.parseDouble(m.group(1)));
            } catch (NumberFormatException ignored) {
            }
        }
    }

    public List<Double> getPtsTimes() {
        return ptsTimes;
    }
}
