package cn.zhangheng.tool.extractor;

import cn.hutool.core.io.IoUtil;
import org.bytedeco.opencv.global.opencv_imgproc;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.Rect;
import org.bytedeco.opencv.opencv_core.RectVector;
import org.bytedeco.opencv.opencv_core.Size;
import org.bytedeco.opencv.opencv_objdetect.CascadeClassifier;
import org.bytedeco.opencv.opencv_objdetect.FaceDetectorYN;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * 人脸检测器（每线程一份，非线程安全，由调用方按线程持有）。
 * <p>
 * 优先使用 YuNet：官方 FaceDetectorYN 封装会把网络输出解码成 [x, y, w, h, 5 个关键点..., score]，
 * 这里只取 bbox 和 score，比手写解析稳（模型换代、输出列数变化都不会错位）。
 * 模型缺失时退回 resources 里的 haarcascade_frontalface_default.xml，保证不因模型问题抛异常。
 * <p>
 * 旧实现的三个致命问题在这里一并修掉了：
 * <ol>
 *     <li>旧代码里的 lbpcascade / profileface 模型文件根本不在 resources 里，加载必然失败；</li>
 *     <li>阈值写死 1.0f，而 YuNet 分数上限就是 1，几乎不可能命中；</li>
 *     <li>静态 CascadeClassifier 被多线程并发调用（OpenCV 非线程安全），结果不可信。</li>
 * </ol>
 *
 * @author: ZhangHeng
 * @version: 2.0
 */
public class FaceDetector implements AutoCloseable {

    /** 模型放在 resources/data 下，运行时解压到临时文件加载 */
    private static final String YUNET_MODEL = "data/face_detection_yunet_2023mar.onnx";
    private static final String HAAR_MODEL = "data/haarcascade_frontalface_default.xml";

    private final FaceDetectorYN yunet;
    private final CascadeClassifier haar;
    private final float scoreThreshold;

    public FaceDetector() {
        this(0.80f);
    }

    public FaceDetector(float scoreThreshold) {
        this.scoreThreshold = scoreThreshold;
        this.yunet = loadYuNet(scoreThreshold);
        this.haar = loadHaar();
    }

    /**
     * YuNet 模型可用性自检：拿一张空白图跑一次推理，能跑通才认为模型兼容。
     * 仓库里自带的 onnx 是单输出 10 列的定制导出，和 OpenCV FaceDetectorYN 期望的
     * cls/obj/bbox 多输出结构对不上，直接使用会在 detect 时抛异常，必须提前探明。
     */
    private static FaceDetectorYN loadYuNet(float scoreThreshold) {
        File model = extractResource(YUNET_MODEL);
        if (model == null) {
            return null;
        }
        FaceDetectorYN detector = null;
        Mat blank = null;
        try {
            detector = FaceDetectorYN.create(model.getAbsolutePath(), "",
                    new Size(96, 96), scoreThreshold, 0.3f, 5000, 0, 0);
            blank = new Mat(96, 96, org.bytedeco.opencv.global.opencv_core.CV_8UC3,
                    new org.bytedeco.opencv.opencv_core.Scalar(0, 0, 0, 0));
            detector.setInputSize(new Size(96, 96));
            detector.detect(blank, new Mat());
            return detector;
        } catch (Exception e) {
            if (detector != null) {
                detector.close();
            }
            return null;
        } finally {
            if (blank != null) {
                blank.close();
            }
        }
    }

    public boolean isAvailable() {
        return yunet != null || haar != null;
    }

    /**
     * 检出所有人脸框（原图坐标）。
     */
    public List<Rect> detect(Mat bgr) {
        if (bgr == null || bgr.empty()) {
            return new ArrayList<>();
        }
        if (yunet != null) {
            List<Rect> rects = detectYuNet(bgr);
            if (!rects.isEmpty() || bgr.cols() < 40 || bgr.rows() < 40) {
                return rects;
            }
            // YuNet 没检出时再用 Haar 兜一次，尽量不漏脸
            return haar == null ? rects : detectHaar(bgr);
        }
        if (haar != null) {
            return detectHaar(bgr);
        }
        return new ArrayList<>();
    }

    private List<Rect> detectYuNet(Mat bgr) {
        List<Rect> list = new ArrayList<>();
        Mat faces = new Mat();
        Mat input = bgr;
        // YuNet 的卷积下采样要求输入宽高能被 32 整除，否则内部会因特征图尺寸不一致直接抛异常。
        // 这里用 BORDER_REPLICATE 补齐到 32 的整数倍，既不改比例也不用坐标换算。
        int padW = (32 - bgr.cols() % 32) % 32;
        int padH = (32 - bgr.rows() % 32) % 32;
        Mat padded = null;
        try {
            if (padW > 0 || padH > 0) {
                padded = new Mat();
                org.bytedeco.opencv.global.opencv_core.copyMakeBorder(bgr, padded, 0, padH, 0, padW,
                        org.bytedeco.opencv.global.opencv_core.BORDER_REPLICATE);
                input = padded;
            }
            yunet.setInputSize(new Size(input.cols(), input.rows()));
            int count = yunet.detect(input, faces);
            if (count <= 0 || faces.rows() < count) {
                return list;
            }
            int cols = faces.cols();
            byte[] rowBytes = new byte[cols * 4];
            float[] row = new float[cols];
            for (int i = 0; i < count; i++) {
                faces.ptr(i).get(rowBytes);
                ByteBuffer.wrap(rowBytes).order(ByteOrder.nativeOrder()).asFloatBuffer().get(row);
                float score = row[cols - 1];
                if (score < scoreThreshold) {
                    continue;
                }
                int x = Math.round(row[0]);
                int y = Math.round(row[1]);
                int w = Math.round(row[2]);
                int h = Math.round(row[3]);
                if (w < 12 || h < 12) {
                    continue;
                }
                x = Math.max(0, Math.min(x, bgr.cols() - 1));
                y = Math.max(0, Math.min(y, bgr.rows() - 1));
                w = Math.min(w, bgr.cols() - x);
                h = Math.min(h, bgr.rows() - y);
                list.add(new Rect(x, y, w, h));
            }
            return list;
        } catch (Exception e) {
            return list;
        } finally {
            faces.close();
            if (padded != null) {
                padded.close();
            }
        }
    }

    private List<Rect> detectHaar(Mat bgr) {
        // Haar 在 720P/1080P 上单帧要 100ms 以上，缩到 360 宽再检测，耗时降一个数量级，
        // 检出框按比例还原到原图坐标即可——人脸只做加分，不参与最终裁剪，精度足够。
        Mat small = null;
        Mat gray = new Mat();
        Mat equalized = new Mat();
        RectVector faces = new RectVector();
        try {
            double scale = Math.min(1.0, 360.0 / Math.max(1, bgr.cols()));
            Mat input = bgr;
            if (scale < 1.0) {
                small = new Mat();
                opencv_imgproc.resize(bgr, small,
                        new Size((int) Math.round(bgr.cols() * scale), (int) Math.round(bgr.rows() * scale)),
                        0, 0, opencv_imgproc.INTER_AREA);
                input = small;
            }
            opencv_imgproc.cvtColor(input, gray, opencv_imgproc.COLOR_BGR2GRAY);
            opencv_imgproc.equalizeHist(gray, equalized);
            haar.detectMultiScale(equalized, faces, 1.1, 5, 0,
                    new Size(24, 24), new Size(4000, 4000));

            List<Rect> list = new ArrayList<>();
            int count = (int) faces.size();
            for (int i = 0; i < count; i++) {
                Rect r = faces.get(i);
                int x = (int) Math.round(r.x() / scale);
                int y = (int) Math.round(r.y() / scale);
                int w = (int) Math.round(r.width() / scale);
                int h = (int) Math.round(r.height() / scale);
                list.add(new Rect(Math.max(0, x), Math.max(0, y),
                        Math.min(w, bgr.cols() - Math.max(0, x)), Math.min(h, bgr.rows() - Math.max(0, y))));
            }
            return list;
        } finally {
            if (small != null) {
                small.close();
            }
            gray.close();
            equalized.close();
            faces.close();
        }
    }

    private static CascadeClassifier loadHaar() {
        File xml = extractResource(HAAR_MODEL);
        if (xml == null) {
            return null;
        }
        try {
            CascadeClassifier classifier = new CascadeClassifier(xml.getAbsolutePath());
            return classifier.empty() ? null : classifier;
        } catch (Exception e) {
            return null;
        }
    }

    /** 从 classpath 取模型，写到 jvm 退出自动删除的临时文件 */
    private static File extractResource(String resource) {
        try (InputStream in = FaceDetector.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                return null;
            }
            String name = resource.substring(resource.lastIndexOf('/') + 1);
            String suffix = name.contains(".") ? name.substring(name.lastIndexOf('.')) : ".bin";
            File temp = File.createTempFile("frame-extractor-", suffix);
            temp.deleteOnExit();
            try (OutputStream out = Files.newOutputStream(temp.toPath())) {
                IoUtil.copy(in, out);
            }
            return temp;
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public void close() {
        if (yunet != null) {
            yunet.close();
        }
    }
}
