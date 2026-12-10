package cn.zhangheng.tool.util;

import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.opencv.global.opencv_core;
import org.bytedeco.opencv.global.opencv_imgproc;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.MatVector;
import org.bytedeco.opencv.opencv_core.Scalar;
import org.bytedeco.opencv.opencv_core.Size;

/**
 * 画面质量度量：全部用 OpenCV 原生算子完成，不做逐像素 Java 循环。
 * <p>
 * 旧实现（ptr(y,x).get() 双层循环）在 1080P 上单帧要几十毫秒到上百毫秒，
 * 这里换成 Laplacian/meanStdDev/threshold/countNonZero 等原生调用，单帧降到毫秒级。
 *
 * @author: ZhangHeng
 * @version: 2.0
 */
public final class PixelMetrics {

    private PixelMetrics() {
    }

    /** 转灰度（已经是单通道则直接返回副本） */
    public static Mat toGray(Mat src) {
        Mat gray = new Mat();
        if (src.channels() == 1) {
            src.copyTo(gray);
        } else {
            opencv_imgproc.cvtColor(src, gray, opencv_imgproc.COLOR_BGR2GRAY);
        }
        return gray;
    }

    /**
     * 清晰度：拉普拉斯响应的方差。
     * 模糊画面高频分量少，方差会明显下降；这是最经典也最稳的清晰度指标。
     */
    public static double laplacianVariance(Mat gray) {
        Mat lap = new Mat();
        Mat mean = new Mat();
        Mat std = new Mat();
        try {
            opencv_imgproc.Laplacian(gray, lap, opencv_core.CV_64F, 3, 1, 0, opencv_core.BORDER_DEFAULT);
            opencv_core.meanStdDev(lap, mean, std);
            double s = std.ptr(0, 0).getDouble();
            return s * s;
        } finally {
            lap.close();
            mean.close();
            std.close();
        }
    }

    /** 均值与标准差：亮度、层次感 */
    public static double[] meanStd(Mat gray) {
        Mat mean = new Mat();
        Mat std = new Mat();
        try {
            opencv_core.meanStdDev(gray, mean, std);
            return new double[]{mean.ptr(0, 0).getDouble(), std.ptr(0, 0).getDouble()};
        } finally {
            mean.close();
            std.close();
        }
    }

    /** 暗像素占比：灰度低于阈值视为暗部，用来剔除黑屏、转场黑场、加载画面 */
    public static double darkRatio(Mat gray, int darkThreshold) {
        Mat mask = new Mat();
        try {
            opencv_imgproc.threshold(gray, mask, darkThreshold, 255, opencv_imgproc.THRESH_BINARY_INV);
            int total = gray.rows() * gray.cols();
            if (total <= 0) {
                return 1.0;
            }
            return (double) opencv_core.countNonZero(mask) / total;
        } finally {
            mask.close();
        }
    }

    /**
     * 色彩丰富度（Hasler-Süsstrunk colorfulness）：
     * rg = R - G，yb = 0.5(R+G) - B，取两个通道的均值与标准差组合。
     * 灰暗、单色画面得分低，色彩饱满的画面得分高。
     */
    public static double colorfulness(Mat bgr) {
        if (bgr.channels() < 3) {
            return 0;
        }
        MatVector channels = new MatVector(3);
        Mat rf = new Mat();
        Mat gf = new Mat();
        Mat bf = new Mat();
        Mat rg = new Mat();
        Mat yb = new Mat();
        Mat rgMean = new Mat();
        Mat rgStd = new Mat();
        Mat ybMean = new Mat();
        Mat ybStd = new Mat();
        try {
            opencv_core.split(bgr, channels);
            Mat b = channels.get(0);
            Mat g = channels.get(1);
            Mat r = channels.get(2);
            b.convertTo(bf, opencv_core.CV_32F);
            g.convertTo(gf, opencv_core.CV_32F);
            r.convertTo(rf, opencv_core.CV_32F);
            // rg = R - G
            opencv_core.subtract(rf, gf, rg);
            // yb = 0.5*(R+G) - B
            opencv_core.addWeighted(rf, 0.5, gf, 0.5, 0, yb);
            opencv_core.subtract(yb, bf, yb);

            opencv_core.meanStdDev(rg, rgMean, rgStd);
            opencv_core.meanStdDev(yb, ybMean, ybStd);

            double mRg = rgMean.ptr(0, 0).getDouble();
            double sRg = rgStd.ptr(0, 0).getDouble();
            double mYb = ybMean.ptr(0, 0).getDouble();
            double sYb = ybStd.ptr(0, 0).getDouble();
            double stdRoot = Math.sqrt(sRg * sRg + sYb * sYb);
            double meanRoot = Math.sqrt(mRg * mRg + mYb * mYb);
            return stdRoot + 0.3 * meanRoot;
        } finally {
            channels.close();
            rf.close();
            gf.close();
            bf.close();
            rg.close();
            yb.close();
            rgMean.close();
            rgStd.close();
            ybMean.close();
            ybStd.close();
        }
    }

    /**
     * dHash：缩到 9x8 灰度，比较左右相邻像素，得到 64 位指纹。
     * 比旧实现的 100 位 aHash 更稳，且 64 位可以直接存 long 做汉明距离。
     */
    public static long dHash(Mat gray) {
        Mat small = new Mat();
        try {
            opencv_imgproc.resize(gray, small, new Size(9, 8), 0, 0, opencv_imgproc.INTER_AREA);
            if (!small.isContinuous()) {
                Mat tmp = small.clone();
                small.close();
                small = tmp;
            }
            byte[] buf = new byte[9 * 8];
            BytePointer ptr = small.data();
            ptr.get(buf);

            long hash = 0L;
            int bit = 0;
            for (int y = 0; y < 8; y++) {
                for (int x = 0; x < 8; x++) {
                    int left = buf[y * 9 + x] & 0xFF;
                    int right = buf[y * 9 + x + 1] & 0xFF;
                    if (left > right) {
                        hash |= (1L << bit);
                    }
                    bit++;
                }
            }
            return hash;
        } finally {
            small.close();
        }
    }

    /** 汉明距离 */
    public static int hamming(long a, long b) {
        return Long.bitCount(a ^ b);
    }

    /**
     * 生成用于运动量/直方图分析的缩略灰度（默认 64x36），返回 unsigned byte 数组。
     */
    public static byte[] thumbnail(Mat gray, int width, int height) {
        Mat small = new Mat();
        try {
            opencv_imgproc.resize(gray, small, new Size(width, height), 0, 0, opencv_imgproc.INTER_AREA);
            if (!small.isContinuous()) {
                Mat tmp = small.clone();
                small.close();
                small = tmp;
            }
            byte[] buf = new byte[width * height];
            BytePointer ptr = small.data();
            ptr.get(buf);
            return buf;
        } finally {
            small.close();
        }
    }

    /** 缩略图平均绝对差，归一化到 0~1，用作运动量 */
    public static double motion(byte[] prev, byte[] cur) {
        if (prev == null || cur == null || prev.length != cur.length || prev.length == 0) {
            return 0;
        }
        long sum = 0;
        for (int i = 0; i < cur.length; i++) {
            sum += Math.abs((cur[i] & 0xFF) - (prev[i] & 0xFF));
        }
        return (double) sum / cur.length / 255.0;
    }

    /** 16 档灰度直方图（归一化） */
    public static double[] histogram(byte[] thumb) {
        double[] hist = new double[16];
        if (thumb == null || thumb.length == 0) {
            return hist;
        }
        for (byte b : thumb) {
            hist[((b & 0xFF) * 16) / 256]++;
        }
        for (int i = 0; i < hist.length; i++) {
            hist[i] /= thumb.length;
        }
        return hist;
    }

    /** 直方图差异：1 - 交集，0=完全一样，1=毫不相干 */
    public static double histogramDiff(double[] a, double[] b) {
        if (a == null || b == null || a.length != b.length) {
            return 0;
        }
        double inter = 0;
        for (int i = 0; i < a.length; i++) {
            inter += Math.min(a[i], b[i]);
        }
        return 1.0 - inter;
    }

    /** 用三通道均值做一个简单的色偏判断，供调试使用 */
    public static Scalar meanBgr(Mat bgr) {
        Mat mean = new Mat();
        try {
            opencv_core.mean(bgr, mean);
            return new Scalar(mean.ptr(0, 0).getDouble(), mean.ptr(0, 1).getDouble(), mean.ptr(0, 2).getDouble(), 0);
        } finally {
            mean.close();
        }
    }
}
