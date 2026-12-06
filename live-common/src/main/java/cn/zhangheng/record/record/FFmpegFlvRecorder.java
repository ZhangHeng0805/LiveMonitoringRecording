package cn.zhangheng.record.record;

import cn.zhangheng.record.video.FlvDownload;
import cn.zhangheng.record.video.ffmpeg.FFmpegProgress;
import com.zhangheng.file.FileUtil;
import com.zhangheng.util.TimeUtil;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/06/02 星期一 00:09
 * @version: 1.0
 * @description: FFmpeg录制
 */
public class FFmpegFlvRecorder extends Recorder {

    private final FlvDownload flvDownload;

    public FFmpegFlvRecorder(String downloadUrl, String saveFilePath, String definition) {
        this(downloadUrl, saveFilePath, definition, null);
    }

    public FFmpegFlvRecorder(String downloadUrl, String saveFilePath, String definition, String ffmpegPath) {
        super(downloadUrl, saveFilePath, definition);
        if (ffmpegPath != null) {
            flvDownload = new FlvDownload(ffmpegPath);
        } else {
            flvDownload = new FlvDownload();
        }
    }

    @Override
    public long getTimeMs() {
        return flvDownload.getFfmpegProgress().getTimeMs();
    }

    @Override
    public long getDownloadSize() {
        return flvDownload.getFfmpegProgress().getSizeByte();
    }

    @Override
    public String getProgressMsg() {
        FFmpegProgress ffmpegProgress = flvDownload.getFfmpegProgress();
        // ffmpeg 还没输出第一行进度时字段是 -1 占位值，直接透出会显示「已录制: -1毫秒 / -1.0 B / -1.0fps」，
        // 这里统一夹到 0，界面和托盘提示都不会再出现负数
        long timeMs = Math.max(0L, ffmpegProgress.getTimeMs());
        long sizeByte = Math.max(0L, ffmpegProgress.getSizeByte());
        float fps = Math.max(0F, ffmpegProgress.getFps());
        float bitrate = Math.max(0F, ffmpegProgress.getBitrate());
        return "已录制: "
                + TimeUtil.formatMSToCn((int) timeMs) + " / "
                + FileUtil.fileSizeStr(sizeByte) + " / "
                + fps + "fps / "
                + bitrate + "kbits/s"
                ;
    }

    @Override
    public void download() {
        flvDownload.download(downloadUrl, saveFilePath, room.getRecordRequestHead());
    }

    @Override
    public void stop(boolean force) {
        super.stop(force);
        flvDownload.stop(force);
    }

    @Override
    public boolean isRunning() {
        return super.isRunning() && flvDownload.isRunning();
    }

    // 示例用法
    public static void main(String[] args) {
        String flvUrl = "https://pull-flv-l26.douyincdn.com/stage/stream-7510992371950078760_or4.flv?arch_hrchy=h1&exp_hrchy=h1&expire=6845c418&major_anchor_level=common&sign=a3f11bfb3a0f7da42112bc72bf92c2ef&t_id=037-20250602011047DE5DAE6B3E4CC10A3E24-rqU2Dx&unique_id=stream-7510992371950078760_139_flv_or4&abr_pts=-800";
        String outputPath = TimeUtil.getNowUnix() + ".flv";

        try {
            System.out.println("开始录制FLV流...");
            Recorder flvStreamRecorder = new FFmpegFlvRecorder(flvUrl, outputPath, "原画");
            flvStreamRecorder.setTimeoutSeconds(60);
            flvStreamRecorder.setProgressCallback(new Recorder.ProgressCallback() {
            });
            flvStreamRecorder.run(false);
        } catch (Exception e) {
            System.err.println("录制过程中出错: " + e.getMessage());
            e.printStackTrace();
        }
    }
}
