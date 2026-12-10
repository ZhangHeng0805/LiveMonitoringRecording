package cn.zhangheng.tool.bean;

import lombok.Data;

/**
 * 单帧的客观质量指标，全部在分析图（缩放后）上计算，取值已归一或约定范围。
 *
 * @author: ZhangHeng
 * @version: 2.0
 */
@Data
public class FrameMetrics {

    /** 拉普拉斯方差：越大越清晰，模糊帧通常 < 20 */
    private double sharpness;

    /** 平均亮度 0~255 */
    private double brightness;

    /** 灰度标准差：画面层次感，纯色/黑屏接近 0 */
    private double contrast;

    /** 色彩丰富度（Hasler-Süsstrunk），黑白画面接近 0 */
    private double colorfulness;

    /** 暗像素（灰度 < 20）占比 0~1 */
    private double darkRatio;

    /** 与上一采样帧的运动量 0~1，越大动作越剧烈 */
    private double motion;

    /** 与上一采样帧的直方图差异 0~1，超过阈值视为换镜头 */
    private double sceneDiff;

    /** 检出人脸数量 */
    private int faceCount;

    /** 人脸面积占画面比例 0~1 */
    private double faceAreaRatio;

    /** 综合得分 0~100 */
    private double score;

    /** 被淘汰的原因，null 表示有效 */
    private String rejectReason;
}
