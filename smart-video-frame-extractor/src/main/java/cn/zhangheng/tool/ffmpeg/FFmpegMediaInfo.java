package cn.zhangheng.tool.ffmpeg;

import cn.zhangheng.record.bean.Constant;
import cn.zhangheng.record.video.ffmpeg.FFmpegService;
import cn.zhangheng.tool.bean.MediaInfo;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 视频基础信息探测：时长 / 分辨率 / 帧率 / 码率。
 * <p>
 * 旧实现靠 sub-string 固定下标+固定流编号文本解析，换个容器或换条流就解析不到；
 * 这里改成正则，只依赖 ffmpeg 稳定输出的关键字段。
 *
 * @author: ZhangHeng
 * @version: 2.0
 */
public class FFmpegMediaInfo extends FFmpegService {

    private static final Pattern DURATION = Pattern.compile("Duration:\\s*(\\d+):(\\d+):(\\d+(?:\\.\\d+)?)");
    private static final Pattern SIZE = Pattern.compile("(\\d{2,5})x(\\d{2,5})");
    private static final Pattern FPS = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*fps");
    private static final Pattern BITRATE = Pattern.compile("bitrate:\\s*([0-9.]+\\s*kb/s)");

    private final MediaInfo info = new MediaInfo();
    private boolean videoStreamFound;

    public FFmpegMediaInfo() {
        this(Constant.FFmpegExePath);
    }

    public FFmpegMediaInfo(String ffmpegExePath) {
        super(ffmpegExePath);
    }

    public MediaInfo getInfo(String videoPath) throws IOException, InterruptedException {
        List<String> list = new ArrayList<>();
        list.add("-hide_banner");
        list.add("-nostdin");
        list.add("-i");
        list.add(videoPath);
        list.add("-frames:v");
        list.add("1");
        list.add("-f");
        list.add("rawvideo");
        list.add("-y");
        list.add("NUL");
        run(list);
        return info;
    }

    @Override
    protected void processResult(String logs) {
        if (logs == null) {
            return;
        }
        if (logs.contains("Duration:")) {
            Matcher d = DURATION.matcher(logs);
            if (d.find()) {
                long h = Long.parseLong(d.group(1));
                long m = Long.parseLong(d.group(2));
                double s = Double.parseDouble(d.group(3));
                info.setDurationMs((long) ((h * 3600 + m * 60 + s) * 1000));
            }
            Matcher b = BITRATE.matcher(logs);
            if (b.find()) {
                info.setBitrate(b.group(1).replace(" ", ""));
            }
            return;
        }
        if (logs.contains("Stream #") && logs.contains("Video:") && !videoStreamFound) {
            Matcher size = SIZE.matcher(logs);
            if (size.find()) {
                info.setWidth(Integer.parseInt(size.group(1)));
                info.setHeight(Integer.parseInt(size.group(2)));
            }
            Matcher fps = FPS.matcher(logs);
            if (fps.find()) {
                info.setFps(Double.parseDouble(fps.group(1)));
            }
            videoStreamFound = info.getWidth() > 0;
        }
    }
}
