package cn.zhangheng.tool;

import cn.zhangheng.record.bean.Constant;
import cn.zhangheng.tool.bean.ExtractResult;
import cn.zhangheng.tool.bean.FrameCandidate;
import cn.zhangheng.tool.config.FrameExtractConfig;
import cn.zhangheng.tool.extractor.VideoFrameExtractor;

import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 命令行入口。
 * <pre>
 * 用法: java -jar smart-video-frame-extractor.jar &lt;视频路径&gt; [输出目录] [最多保留张数]
 *   可选 -Dffmpeg.path=xxx 指定 ffmpeg 位置
 * </pre>
 *
 * @author: ZhangHeng
 * @version: 2.0
 */
public class Main {

    /** 无参运行时用这个样例做冒烟测试 */
    private static final String DEFAULT_VIDEO =
            "D:\\直播录屏\\live-monitor-record\\【星曦向荣】直播监听工具\\抖音\\小兰花[622216334529]\\2026-11-29\\【小兰花】抖音直播录制2026-11-29 23-28-48[小兰花来了].mp4";

    public static void main(String[] args) throws Exception {
        String videoSource = args.length > 0 ? args[0] : DEFAULT_VIDEO;
        Path videoPath = Paths.get(videoSource);
        Path parent = videoPath.getParent();

        String resultDir = args.length > 1
                ? args[1]
                : Paths.get(parent == null ? "." : parent.toString(), "video_frames").toString();
        String tempDir = Paths.get(resultDir, "temp_frames").toString();

        FrameExtractConfig config = new FrameExtractConfig();
        config.setFfmpegPath(System.getProperty("ffmpeg.path", Constant.FFmpegExePath));
        if (args.length > 2) {
            config.setMaxFrames(Integer.parseInt(args[2]));
        }
        // 采样间隔 <=0 表示按视频时长自动选择
        config.setSampleIntervalSeconds(0);

        System.out.println("视频: " + videoSource);
        System.out.println("输出: " + resultDir);

        long sta = System.currentTimeMillis();
        ExtractResult result = new VideoFrameExtractor(videoSource, tempDir, resultDir)
                .setConfig(config)
                .run();

        System.out.println("---------------- 结果 ----------------");
        System.out.println("时长(ms): " + result.getDurationMs() + "  分辨率: " + result.getWidth() + "x" + result.getHeight());
        System.out.println("采样方式: " + result.getSamplingMode() + "  间隔: " + result.getIntervalSeconds() + "s");
        System.out.println("采样: " + result.getSampledCount() + "  合格: " + result.getValidCount()
                + "  镜头: " + result.getShotCount() + "  输出: " + result.getSavedCount());
        for (FrameCandidate f : result.getFrames()) {
            System.out.printf("  %s  score=%.1f  sharp=%.1f  face=%d%n",
                    f.timeLabel(), f.getMetrics().getScore(), f.getMetrics().getSharpness(), f.getMetrics().getFaceCount());
        }
        if (result.getReportPath() != null) {
            System.out.println("报告: " + result.getReportPath());
        }
        System.out.println("总耗时: " + (System.currentTimeMillis() - sta) + "ms");
    }
}
