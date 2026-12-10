package cn.zhangheng.tool.extractor;

import cn.zhangheng.tool.bean.ExtractResult;

/**
 * 旧批处理入口，已废弃。
 * <p>
 * 原实现与 {@link VideoFrameExtractor} 是两套并行逻辑（一次性抽帧到临时目录、
 * 按 totalScore 排序取前 N、汉明距离去重），行为与新流水线冲突，容易两边改出不同结果。
 * 现在统一收敛到 {@link VideoFrameExtractor}，这里只保留一个兼容壳子。
 *
 * @author: ZhangHeng
 * @version: 2.0
 * @deprecated 使用 {@link VideoFrameExtractor}
 */
@Deprecated
public class SmartVideoFrameExtractor {

    private final VideoFrameExtractor delegate;

    public SmartVideoFrameExtractor(String videoFilePath) {
        this(videoFilePath, "video_temp_frames", "video_high_quality_frames");
    }

    public SmartVideoFrameExtractor(String video, String tempDir, String resDir) {
        this.delegate = new VideoFrameExtractor(video, tempDir, resDir);
    }

    public VideoFrameExtractor delegate() {
        return delegate;
    }

    public ExtractResult run() throws Exception {
        return delegate.run();
    }

    public void stop() {
        delegate.stop();
    }
}
