package cn.zhangheng.tool.extractor;

import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.Rect;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 人脸打分的线程安全封装：每个工作线程各持一份检测器。
 * <p>
 * OpenCV 的 Net / CascadeClassifier 不是线程安全的，旧代码把静态 CascadeClassifier
 * 直接丢进 8 线程里跑，轻则结果错乱重则 JVM 崩溃，这里按线程隔离解决。
 *
 * @author: ZhangHeng
 * @version: 2.0
 */
public class FaceScorer implements AutoCloseable {

    /** 单帧人脸统计结果 */
    public static class Stat {
        public final int count;
        public final double areaRatio;

        Stat(int count, double areaRatio) {
            this.count = count;
            this.areaRatio = areaRatio;
        }

        static final Stat NONE = new Stat(0, 0);
    }

    private final boolean enabled;
    private final ThreadLocal<FaceDetector> local;
    private final List<FaceDetector> created = Collections.synchronizedList(new ArrayList<>());

    public FaceScorer(boolean enabled) {
        this.enabled = enabled;
        this.local = ThreadLocal.withInitial(() -> {
            FaceDetector detector = new FaceDetector();
            created.add(detector);
            return detector;
        });
    }

    public Stat score(Mat bgr) {
        if (!enabled || bgr == null || bgr.empty()) {
            return Stat.NONE;
        }
        try {
            FaceDetector detector = local.get();
            if (!detector.isAvailable()) {
                return Stat.NONE;
            }
            List<Rect> faces = detector.detect(bgr);
            if (faces.isEmpty()) {
                return Stat.NONE;
            }
            double area = (double) bgr.cols() * bgr.rows();
            double faceArea = 0;
            for (Rect r : faces) {
                faceArea += (double) r.width() * r.height();
            }
            return new Stat(faces.size(), Math.min(1.0, faceArea / area));
        } catch (Exception e) {
            return Stat.NONE;
        }
    }

    @Override
    public void close() {
        synchronized (created) {
            for (FaceDetector detector : created) {
                try {
                    detector.close();
                } catch (Exception ignored) {
                }
            }
            created.clear();
        }
    }
}
