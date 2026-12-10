package cn.zhangheng.tool.extractor;

import cn.zhangheng.tool.bean.FrameMetrics;
import cn.zhangheng.tool.config.FrameExtractConfig;
import cn.zhangheng.tool.util.PixelMetrics;
import org.bytedeco.opencv.global.opencv_imgcodecs;
import org.bytedeco.opencv.opencv_core.Mat;

import java.io.File;

/**
 * 单帧分析：算出全部客观质量指标和指纹。
 * <p>
 * 所有像素级运算都走 OpenCV 原生实现，一帧 640 宽的分析图在毫秒级完成，
 * 因此可以多线程对整段直播录像做密集采样，而不是像旧实现那样只能稀疏抽几帧。
 * <p>
 * 运动量、镜头切换、综合得分依赖前后帧关系，不在这里算，交给 {@link ScoreCalculator} 顺序补算。
 *
 * @author: ZhangHeng
 * @version: 2.0
 */
public class FrameAnalyzer implements AutoCloseable {

    /** 一帧的分析产物 */
    public static class FrameAnalysis {
        public final FrameMetrics metrics = new FrameMetrics();
        /** 64x36 灰度缩略图，用于算运动量与直方图，约 2.3KB */
        public byte[] thumbnail;
        /** 16 档灰度直方图（归一化） */
        public double[] histogram;
        /** dHash 指纹 */
        public long hash;
        public boolean decoded;

        public FrameMetrics getMetrics() {
            return metrics;
        }
    }

    private final FrameExtractConfig config;
    private final FaceScorer faceScorer;

    public FrameAnalyzer(FrameExtractConfig config) {
        this.config = config;
        this.faceScorer = new FaceScorer(config.isFaceBoost());
    }

    /**
     * 分析一张图。方法内部只读文件、不共享可变状态，可多线程并发调用。
     */
    public FrameAnalysis analyze(File file) {
        FrameAnalysis result = new FrameAnalysis();
        Mat src = null;
        Mat gray = null;
        try {
            src = opencv_imgcodecs.imread(file.getAbsolutePath(), opencv_imgcodecs.IMREAD_COLOR);
            if (src == null || src.empty()) {
                result.metrics.setRejectReason("图片读取失败");
                return result;
            }
            result.decoded = true;
            gray = PixelMetrics.toGray(src);

            FrameMetrics m = result.metrics;
            m.setSharpness(PixelMetrics.laplacianVariance(gray));
            double[] meanStd = PixelMetrics.meanStd(gray);
            m.setBrightness(meanStd[0]);
            m.setContrast(meanStd[1]);
            m.setDarkRatio(PixelMetrics.darkRatio(gray, 20));
            m.setColorfulness(PixelMetrics.colorfulness(src));

            result.hash = PixelMetrics.dHash(gray);
            result.thumbnail = PixelMetrics.thumbnail(gray, 64, 36);
            result.histogram = PixelMetrics.histogram(result.thumbnail);

            if (config.isFaceBoost()) {
                FaceScorer.Stat stat = faceScorer.score(src);
                m.setFaceCount(stat.count);
                m.setFaceAreaRatio(stat.areaRatio);
            }

            m.setRejectReason(rejectReason(m));
            return result;
        } catch (Exception e) {
            result.metrics.setRejectReason("分析异常: " + e.getMessage());
            return result;
        } finally {
            if (src != null) {
                src.close();
            }
            if (gray != null) {
                gray.close();
            }
        }
    }

    /** 硬门槛：黑屏、模糊、过暗、过曝的帧直接淘汰，不参与排序 */
    private String rejectReason(FrameMetrics m) {
        if (m.getDarkRatio() > config.getMaxDarkRatio()) {
            return String.format("暗场(暗像素%.0f%%)", m.getDarkRatio() * 100);
        }
        if (m.getSharpness() < config.getMinSharpness()) {
            return String.format("模糊(清晰度%.1f)", m.getSharpness());
        }
        if (m.getContrast() < config.getMinContrast()) {
            return String.format("无层次(对比度%.1f)", m.getContrast());
        }
        if (m.getBrightness() < config.getMinBrightness()) {
            return String.format("过暗(亮度%.0f)", m.getBrightness());
        }
        if (m.getBrightness() > config.getMaxBrightness()) {
            return String.format("过曝(亮度%.0f)", m.getBrightness());
        }
        return null;
    }

    @Override
    public void close() {
        faceScorer.close();
    }
}
