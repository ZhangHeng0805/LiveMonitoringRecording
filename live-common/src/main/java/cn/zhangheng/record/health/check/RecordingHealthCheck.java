package cn.zhangheng.record.health.check;

import cn.zhangheng.record.alert.AlertLevel;
import cn.zhangheng.record.bean.Setting;
import cn.zhangheng.record.health.HealthSnapshot;
import cn.zhangheng.record.health.RoomHealthCheck;
import cn.zhangheng.record.health.RoomHealthContext;

import java.util.concurrent.TimeUnit;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: 录制健康检查：启动超时、直播中长时间没有录制器、体积停滞（可自动重启）、异常次数超限。
 * 一场直播内最多自动重启 3 次、间隔 5 分钟，避免「重启 → 仍失败 → 再重启」死循环。
 */
public class RecordingHealthCheck implements RoomHealthCheck {

    private static final int MAX_RESTART_PER_SESSION = 3;
    private static final long RESTART_GAP_MS = TimeUnit.MINUTES.toMillis(5);

    /** 录制启动排队开始时间 */
    private long pendingSinceMs;
    /** 没有录制器的开始时间 */
    private long noRecorderSinceMs;
    /** 上一次看到的文件体积，-1 表示还没建立基线 */
    private long lastSize = -1;
    /** 上一次体积增长的时间 */
    private long lastGrowMs;
    /** 当前录制器的启动时间，用于识别换了一路录制 */
    private long lastRecorderStartMs;
    /** 上次自动重启时间 */
    private long lastRestartMs;
    private int stallCount;
    private int restartCount;

    @Override
    public String code() {
        return "recording";
    }

    @Override
    public boolean enabled(Setting setting) {
        return setting.isRecordHealthEnabled();
    }

    @Override
    public int intervalSeconds(Setting setting) {
        return setting.getRecordHealthIntervalSec();
    }

    public int getStallCount() {
        return stallCount;
    }

    public int getRestartCount() {
        return restartCount;
    }

    @Override
    public void reset() {
        pendingSinceMs = 0;
        noRecorderSinceMs = 0;
        lastSize = -1;
        lastGrowMs = 0;
        lastRecorderStartMs = 0;
        lastRestartMs = 0;
        stallCount = 0;
        restartCount = 0;
    }

    @Override
    public void check(RoomHealthContext context) {
        HealthSnapshot snapshot = context.getSnapshot();
        if (snapshot == null) {
            return;
        }
        if (!snapshot.isLiving()) {
            // 下播后状态清零，下一场重新开始计数（重启次数也重新给 3 次）
            reset();
            return;
        }
        Setting setting = context.getSetting();
        long now = context.getNow();
        String room = snapshot.displayName();

        // 1. 启动超时：开了录制但录制器一直没建起来
        if (snapshot.isRecordEnabled() && snapshot.isStartPending() && !snapshot.isRecorderRunning()) {
            if (pendingSinceMs <= 0) {
                pendingSinceMs = now;
            }
            long timeout = Math.max(30, setting.getRecordHealthStartupTimeoutSec()) * 1000L;
            if (now - pendingSinceMs > timeout) {
                context.alert(AlertLevel.WARN, "start-timeout",
                        "录制启动超时 · " + room,
                        "已开播且录制已开启，但录制器超过 " + (timeout / 1000) + " 秒仍未就绪。\n"
                                + "常见原因：取不到直播流、ffmpeg 启动失败、录制目录不可写。\n"
                                + "本场次会继续按监听周期重试。");
            }
        } else {
            pendingSinceMs = 0;
        }

        // 2. 直播中、录制开关打开，却长时间没有录制器
        if (snapshot.isRecordEnabled() && !snapshot.isRecorderPresent() && !snapshot.isStartPending()) {
            if (noRecorderSinceMs <= 0) {
                noRecorderSinceMs = now;
            }
            long timeout = Math.max(30, setting.getRecordHealthStartupTimeoutSec()) * 1000L;
            if (now - noRecorderSinceMs > timeout) {
                context.alert(AlertLevel.WARN, "no-recorder",
                        "直播中但未在录制 · " + room,
                        "录制开关是打开的，但已经 " + (timeout / 1000) + " 秒没有可用的录制器。\n"
                                + "请检查面板里的录制状态，或确认直播流是否可用。");
            }
        } else {
            noRecorderSinceMs = 0;
        }

        // 3. 录制停滞：体积长时间不增长
        if (snapshot.isRecorderRunning()) {
            long minBytes = Math.max(1024L, setting.getRecordHealthStallMinBytes());
            if (lastSize < 0 || lastRecorderStartMs != snapshot.getRecorderStartMs()) {
                // 新的一路录制：重新建立基线
                lastRecorderStartMs = snapshot.getRecorderStartMs();
                lastSize = snapshot.getSizeBytes();
                lastGrowMs = now;
                stallCount = 0;
            } else if (snapshot.getSizeBytes() > lastSize + minBytes) {
                lastSize = snapshot.getSizeBytes();
                lastGrowMs = now;
                stallCount = 0;
            } else {
                long window = Math.max(60, setting.getRecordHealthStallWindowSec()) * 1000L;
                if (now - lastGrowMs > window) {
                    stallCount++;
                    lastGrowMs = now;
                    AlertLevel level = stallCount >= 3 ? AlertLevel.ERROR : AlertLevel.WARN;
                    String restartNote;
                    boolean willRestart = false;
                    if (!setting.isRecordHealthAutoRestart()) {
                        restartNote = "未开启自动重启，请手动检查。";
                    } else if (restartCount >= MAX_RESTART_PER_SESSION) {
                        restartNote = "本场次已自动重启 " + restartCount + " 次，已达上限，等待人工处理。";
                    } else if (now - lastRestartMs < RESTART_GAP_MS) {
                        restartNote = "距上次自动重启不足 " + (RESTART_GAP_MS / 60000) + " 分钟，暂不重复重启。";
                    } else {
                        willRestart = true;
                        restartNote = "已触发自动重启录制（本场次第 " + (restartCount + 1) + " 次尝试）。";
                    }
                    context.alert(level, "record-stall",
                            "录制疑似停滞 · " + room,
                            "录制文件在 " + (window / 1000) + " 秒内几乎没有增长（当前 "
                                    + com.zhangheng.file.FileUtil.fileSizeStr(snapshot.getSizeBytes()) + "）。\n"
                                    + "文件：" + (snapshot.getSaveFilePath() == null ? "-" : snapshot.getSaveFilePath()) + "\n"
                                    + restartNote);
                    if (willRestart) {
                        restartCount++;
                        lastRestartMs = now;
                        context.restartRecording();
                    }
                }
            }
        } else {
            lastSize = -1;
            stallCount = 0;
        }

        // 4. 录制异常次数达到阈值
        int errorLimit = Math.max(1, setting.getRecordHealthErrorLimit());
        if (snapshot.getRecentErrorCount() >= errorLimit) {
            context.alert(AlertLevel.ERROR, "error-loop",
                    "录制反复异常 · " + room,
                    "最近 " + setting.getRecordHealthErrorWindowSec() + " 秒内录制异常 "
                            + snapshot.getRecentErrorCount() + " 次（阈值 " + errorLimit + "）。\n"
                            + "请检查 ffmpeg/网络/磁盘，必要时停止本房间监听后重启。");
        }
    }
}
