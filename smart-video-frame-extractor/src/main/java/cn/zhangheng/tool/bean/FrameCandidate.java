package cn.zhangheng.tool.bean;

import lombok.Data;

import java.nio.file.Path;

/**
 * 一张候选画面：分析图 + 指标 + 时间点。
 *
 * @author: ZhangHeng
 * @version: 2.0
 */
@Data
public class FrameCandidate {

    /** 采样序号，从 1 开始 */
    private int index;

    /** 在视频里的时间点（毫秒） */
    private long timeMs;

    /** 分析用小图路径 */
    private Path analysisPath;

    /** dHash 指纹，用于去重 */
    private long hash;

    /** 64x36 灰度缩略图，用于算运动量与直方图 */
    private byte[] thumbnail;

    /** 16 档灰度直方图（归一化），用于切分镜头 */
    private double[] histogram;

    /** 质量指标 */
    private FrameMetrics metrics;

    /** 所属镜头序号，由后处理按直方图差异分段得到 */
    private int shotIndex;

    /** 最终原图保存路径，仅被选中的帧有值 */
    private Path savedPath;

    public String timeLabel() {
        long ms = Math.max(0, timeMs);
        long h = ms / 3600000;
        long m = (ms % 3600000) / 60000;
        long s = (ms % 60000) / 1000;
        long milli = ms % 1000;
        return String.format("%02d:%02d:%02d.%03d", h, m, s, milli);
    }
}
