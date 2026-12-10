package cn.zhangheng.tool.extractor;

import cn.zhangheng.tool.bean.FrameCandidate;
import cn.zhangheng.tool.bean.FrameMetrics;
import cn.zhangheng.tool.config.FrameExtractConfig;
import cn.zhangheng.tool.util.PixelMetrics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 顺序补算帧间指标与综合得分。
 * <p>
 * 两个关键设计：
 * <ol>
 *     <li>运动量、镜头切换依赖"上一帧"，必须按时间顺序算，不能并行；</li>
 *     <li>各分量的归一化参考值取本视频自身的 P90 分位，而不是写死的绝对值。
 *         因为清晰度、色彩这些指标和分辨率、码率、画面内容强相关，
 *         固定阈值必然在一部分视频上"全部满分"、在另一部分上"全部不及格"，
 *         旧实现就是这么把打分搞失效的。用分位数能让"这条视频里最好的一批帧"稳定拿到高分。</li>
 * </ol>
 *
 * @author: ZhangHeng
 * @version: 2.0
 */
public final class ScoreCalculator {

    /** 分位点：用 P90 作为"满分参考"，避免个别极端帧把分母拉飞 */
    private static final double PERCENTILE = 0.90;

    private ScoreCalculator() {
    }

    /**
     * 按时间顺序填充运动量、镜头差异与综合得分。
     *
     * @param candidates 已按时间升序的候选帧
     */
    public static void fill(List<FrameCandidate> candidates, FrameExtractConfig config) {
        if (candidates == null || candidates.isEmpty()) {
            return;
        }

        // 第一遍：帧间指标（必须顺序）
        byte[] prevThumb = null;
        double[] prevHist = null;
        List<Double> sharps = new ArrayList<>(candidates.size());
        List<Double> contrasts = new ArrayList<>(candidates.size());
        List<Double> colors = new ArrayList<>(candidates.size());
        List<Double> motions = new ArrayList<>(candidates.size());
        for (FrameCandidate c : candidates) {
            FrameMetrics m = c.getMetrics();
            m.setMotion(PixelMetrics.motion(prevThumb, c.getThumbnail()));
            m.setSceneDiff(prevHist == null ? 0 : PixelMetrics.histogramDiff(prevHist, c.getHistogram()));
            sharps.add(m.getSharpness());
            contrasts.add(m.getContrast());
            colors.add(m.getColorfulness());
            motions.add(m.getMotion());
            prevThumb = c.getThumbnail();
            prevHist = c.getHistogram();
        }

        // 第二遍：用本片分位数归一化后打分
        double sharpRef = Math.max(config.getSharpnessRef(), percentile(sharps));
        double contrastRef = Math.max(config.getContrastRef(), percentile(contrasts));
        double colorRef = Math.max(config.getColorfulnessRef(), percentile(colors));
        double motionRef = Math.max(config.getMotionRef(), percentile(motions));

        for (FrameCandidate c : candidates) {
            c.getMetrics().setScore(score(c.getMetrics(), config, sharpRef, contrastRef, colorRef, motionRef));
        }
    }

    /**
     * 综合打分：各分量归一到 0~1 后加权，人脸只是一个小加分项而不是保留前提。
     * 分数 0~100，用于排序和"保底取前 N"。
     */
    public static double score(FrameMetrics m, FrameExtractConfig config,
                               double sharpRef, double contrastRef, double colorRef, double motionRef) {
        double sharpN = clamp(m.getSharpness() / Math.max(1e-6, sharpRef));
        double contrastN = clamp(m.getContrast() / Math.max(1e-6, contrastRef));
        double colorN = clamp(m.getColorfulness() / Math.max(1e-6, colorRef));
        double motionN = clamp(m.getMotion() / Math.max(1e-6, motionRef));
        // 亮度：128 附近最高，越偏暗/越偏白得分越低
        double brightN = clamp(1.0 - Math.abs(m.getBrightness() - 128.0) / 128.0);

        double base = config.getWSharpness() * sharpN
                + config.getWBrightness() * brightN
                + config.getWContrast() * contrastN
                + config.getWColorfulness() * colorN
                + config.getWMotion() * motionN;

        double faceN = 0;
        if (m.getFaceCount() > 0) {
            // 人脸占画面 20% 即接近满分，再多也不额外加分
            faceN = clamp(m.getFaceAreaRatio() / 0.20);
        }
        double weight = config.getFaceWeight();
        return (base + weight * faceN) / (1 + weight) * 100.0;
    }

    private static double percentile(List<Double> values) {
        if (values == null || values.isEmpty()) {
            return 0;
        }
        List<Double> copy = new ArrayList<>(values);
        Collections.sort(copy);
        int idx = (int) Math.floor(PERCENTILE * (copy.size() - 1));
        idx = Math.max(0, Math.min(copy.size() - 1, idx));
        return copy.get(idx);
    }

    private static double clamp(double v) {
        if (Double.isNaN(v)) {
            return 0;
        }
        return Math.max(0, Math.min(1, v));
    }
}
