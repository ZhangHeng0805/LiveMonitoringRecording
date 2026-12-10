package cn.zhangheng.tool.extractor;

import cn.zhangheng.tool.bean.ExtractResult;
import cn.zhangheng.tool.bean.FrameCandidate;
import cn.zhangheng.tool.bean.FrameMetrics;

import java.io.File;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * 输出 frames.json：记录视频信息、抽样规模、每张入选画面的时间点与各项指标。
 * <p>
 * 手工拼接 JSON，避免为了一个报告引入额外 json 依赖。
 * 报告的价值在于：调阈值的时候能直接看出"为什么这一帧被选中"，
 * 而不是只看到一堆图片靠猜。
 *
 * @author: ZhangHeng
 * @version: 2.0
 */
public final class ReportWriter {

    private ReportWriter() {
    }

    public static String write(ExtractResult result, File dir) {
        File file = new File(dir, "frames.json");
        try (Writer w = new OutputStreamWriter(Files.newOutputStream(file.toPath()), StandardCharsets.UTF_8)) {
            StringBuilder sb = new StringBuilder();
            sb.append("{\n");
            sb.append("  \"video\": \"").append(escape(result.getVideoPath())).append("\",\n");
            sb.append("  \"durationMs\": ").append(result.getDurationMs()).append(",\n");
            sb.append("  \"width\": ").append(result.getWidth()).append(",\n");
            sb.append("  \"height\": ").append(result.getHeight()).append(",\n");
            sb.append("  \"samplingMode\": \"").append(escape(result.getSamplingMode())).append("\",\n");
            sb.append("  \"intervalSeconds\": ").append(num(result.getIntervalSeconds())).append(",\n");
            sb.append("  \"sampledCount\": ").append(result.getSampledCount()).append(",\n");
            sb.append("  \"validCount\": ").append(result.getValidCount()).append(",\n");
            sb.append("  \"savedCount\": ").append(result.getSavedCount()).append(",\n");
            sb.append("  \"shotCount\": ").append(result.getShotCount()).append(",\n");
            sb.append("  \"elapsedMs\": ").append(result.getElapsedMs()).append(",\n");
            sb.append("  \"frames\": [\n");

            for (int i = 0; i < result.getFrames().size(); i++) {
                FrameCandidate c = result.getFrames().get(i);
                FrameMetrics m = c.getMetrics();
                sb.append("    {")
                        .append("\"index\": ").append(c.getIndex()).append(", ")
                        .append("\"timeMs\": ").append(c.getTimeMs()).append(", ")
                        .append("\"time\": \"").append(c.timeLabel()).append("\", ")
                        .append("\"shot\": ").append(c.getShotIndex()).append(", ")
                        .append("\"score\": ").append(num(m.getScore())).append(", ")
                        .append("\"sharpness\": ").append(num(m.getSharpness())).append(", ")
                        .append("\"brightness\": ").append(num(m.getBrightness())).append(", ")
                        .append("\"contrast\": ").append(num(m.getContrast())).append(", ")
                        .append("\"colorfulness\": ").append(num(m.getColorfulness())).append(", ")
                        .append("\"motion\": ").append(num(m.getMotion())).append(", ")
                        .append("\"faceCount\": ").append(m.getFaceCount()).append(", ")
                        .append("\"file\": \"")
                        .append(escape(c.getSavedPath() == null ? "" : c.getSavedPath().getFileName().toString()))
                        .append("\"}");
                if (i < result.getFrames().size() - 1) {
                    sb.append(',');
                }
                sb.append('\n');
            }
            sb.append("  ]\n}\n");
            w.write(sb.toString());
            return file.getAbsolutePath();
        } catch (IOException e) {
            return null;
        }
    }

    private static String num(double v) {
        if (Double.isNaN(v)) {
            return "0";
        }
        return String.format("%.2f", v);
    }

    private static String escape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
