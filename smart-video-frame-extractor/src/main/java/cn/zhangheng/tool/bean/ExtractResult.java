package cn.zhangheng.tool.bean;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 提取结果：按时间顺序排好的精彩画面 + 运行统计。
 *
 * @author: ZhangHeng
 * @version: 2.0
 */
@Data
public class ExtractResult {

    private String videoPath;

    /** 视频时长（毫秒），探测失败时为 0 */
    private long durationMs;

    /** 视频宽高 */
    private int width;
    private int height;

    /** 实际采样帧数 */
    private int sampledCount;

    /** 通过硬门槛（清晰/亮度/对比度）的帧数 */
    private int validCount;

    /** 输出帧数 */
    private int savedCount;

    /** 镜头数量 */
    private int shotCount;

    /** 分析采样间隔（秒） */
    private double intervalSeconds;

    /** 采样方式说明 */
    private String samplingMode;

    /** 总耗时（毫秒） */
    private long elapsedMs;

    /** 输出目录 */
    private String resultDir;

    /** frames.json 路径，未生成时为 null */
    private String reportPath;

    /** 被选中的帧，按时间升序 */
    private List<FrameCandidate> frames = new ArrayList<>();

    public void addFrame(FrameCandidate frame) {
        frames.add(frame);
    }
}
