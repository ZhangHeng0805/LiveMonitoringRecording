package cn.zhangheng.tool.ffmpeg;

import cn.zhangheng.record.video.ffmpeg.FFmpegService;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 输出遍：按精确时间点回抽原始分辨率画面。
 * <p>
 * 只对最终入选的几十张图执行，每次都是 -ss 精确定位后解码一帧，
 * 所以输出是原始分辨率、无缩放无裁切的完整画面，
 * 兼得"分析阶段快"和"输出阶段清晰"。
 *
 * @author: ZhangHeng
 * @version: 2.0
 */
public class FFmpegFrameGrabber extends FFmpegService {

    public FFmpegFrameGrabber(String ffmpegPath) {
        super(ffmpegPath);
    }

    /**
     * 抽某一时刻的原始分辨率帧。
     *
     * @param video   源视频
     * @param seconds 时间点（秒）
     * @param out     输出图片
     * @param quality jpg 质量，1 最好
     * @return 是否成功
     */
    public boolean grab(String video, double seconds, File out, int quality) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        cmd.add("-y");
        cmd.add("-hide_banner");
        cmd.add("-nostdin");
        cmd.add("-loglevel");
        cmd.add("error");
        // -ss 放在 -i 之前：先按关键帧快速定位，再精确解码到目标时间，比全程解码快得多
        cmd.add("-ss");
        cmd.add(String.format("%.3f", Math.max(0, seconds)));
        cmd.add("-i");
        cmd.add(video);
        cmd.add("-map");
        cmd.add("0:v:0");
        cmd.add("-an");
        cmd.add("-sn");
        cmd.add("-dn");
        cmd.add("-frames:v");
        cmd.add("1");
        cmd.add("-q:v");
        cmd.add(String.valueOf(quality));
        cmd.add(out.getAbsolutePath());

        int code = run(cmd);
        return code == 0 && out.exists() && out.length() > 0;
    }

    @Override
    protected void processResult(String logs) {
        // 只在出错时打日志，正常情况 ffmpeg 没有输出
        if (logs != null && !logs.isEmpty()) {
            log.debug("grab: {}", logs);
        }
    }
}
