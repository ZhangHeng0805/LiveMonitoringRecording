package cn.zhangheng.tool.config;

import cn.zhangheng.record.bean.Constant;
import lombok.Data;

/**
 * 抽帧与选帧参数。
 * <p>
 * 设计原则：所有阈值都有保守默认值，未知分辨率的视频也能跑出结果；
 * 需要针对某类直播调优时，只改这里，不去动算法代码。
 *
 * @author: ZhangHeng
 * @version: 2.0
 */
@Data
public class FrameExtractConfig {

    /**
     * 采样方式
     */
    public enum Sampling {
        /** 按视频时长自动选择：长视频用关键帧模式，短视频逐帧按间隔采样 */
        AUTO,
        /** 按固定时间间隔（fps 滤镜）均匀采样，时间轴最均匀，解码开销最大 */
        FPS,
        /** 只解码关键帧（I 帧），速度提升一个数量级，采样间隔由 GOP 决定 */
        KEYFRAME
    }

    /** ffmpeg 可执行文件路径 */
    private String ffmpegPath = Constant.FFmpegExePath;

    private Sampling sampling = Sampling.AUTO;

    /** 采样间隔（秒）；<=0 时按视频时长自动推算 */
    private double sampleIntervalSeconds = 0;

    /** 分析图宽度，越小越快；只影响打分，不影响最终输出分辨率 */
    private int analysisWidth = 640;

    /** 最终保留的精彩画面数量 */
    private int maxFrames = 30;

    /** 任意两张输出帧的最小时间间隔（秒），避免同一画面挨着出好几张 */
    private double minIntervalSeconds = 3.0;

    /** 拉普拉斯方差下限（分析图宽度下的绝对值），低于此值视为模糊帧 */
    private double minSharpness = 25.0;

    /** 暗像素占比上限，超过视为黑屏/转场黑场 */
    private double maxDarkRatio = 0.88;

    /** 灰度标准差下限，过低说明画面平淡（纯色背景、黑屏） */
    private double minContrast = 8.0;

    /** 平均亮度下限 / 上限，超出视为过暗 / 过曝 */
    private double minBrightness = 22.0;
    private double maxBrightness = 238.0;

    /** 是否启用人脸加分（画面有人脸时略微加权，不作为保留前提） */
    private boolean faceBoost = true;

    /** 人脸加分权重，最终分数会按 1+faceWeight 归一 */
    private double faceWeight = 0.15;

    /** 镜头切换阈值：相邻帧灰度直方图差异超过该值即认为换镜头（0~1） */
    private double shotThreshold = 0.40;

    /** dHash 汉明距离阈值，<= 该值视为同一画面 */
    private int hashDistance = 6;

    /** 打分线程数，0 = min(8, CPU 核数) */
    private int threads = 0;

    /** 输出 jpg 质量（ffmpeg -q:v，1 最好 31 最差） */
    private int jpegQuality = 2;

    /** 是否输出 frames.json 明细报告 */
    private boolean writeReport = true;

    /** 是否保留分析用的临时帧 */
    private boolean keepTemp = false;

    /** 分数权重（不含人脸，合计 1.0） */
    private double wSharpness = 0.38;
    private double wBrightness = 0.18;
    private double wContrast = 0.14;
    private double wColorfulness = 0.16;
    private double wMotion = 0.14;

    /** 清晰度归一化参考值：拉普拉斯方差达到该值记满分 */
    private double sharpnessRef = 420.0;
    /** 灰度标准差达到该值记满分 */
    private double contrastRef = 55.0;
    /** 色彩丰富度达到该值记满分 */
    private double colorfulnessRef = 55.0;
    /** 帧间运动量达到该值记满分 */
    private double motionRef = 0.18;

    public int resolveThreads() {
        if (threads > 0) {
            return threads;
        }
        return Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors()));
    }

    /**
     * 按视频时长推导采样间隔：
     * 短视频密一点保证不漏精彩瞬间，长视频稀一点保证耗时可接受。
     */
    public double resolveIntervalSeconds(long durationMs) {
        if (sampleIntervalSeconds > 0) {
            return sampleIntervalSeconds;
        }
        double seconds = durationMs > 0 ? durationMs / 1000.0 : 0;
        if (seconds <= 0) {
            return 2.0;
        }
        if (seconds <= 60) {
            return 1.0;
        }
        if (seconds <= 10 * 60) {
            return 2.0;
        }
        if (seconds <= 60 * 60) {
            return 3.0;
        }
        if (seconds <= 3 * 60 * 60) {
            return 5.0;
        }
        return 8.0;
    }

    /**
     * AUTO 模式：超过 20 分钟的视频改用关键帧采样，避免整段解码。
     */
    public Sampling resolveSampling(long durationMs) {
        if (sampling != Sampling.AUTO) {
            return sampling;
        }
        return durationMs > 20 * 60 * 1000L ? Sampling.KEYFRAME : Sampling.FPS;
    }
}
