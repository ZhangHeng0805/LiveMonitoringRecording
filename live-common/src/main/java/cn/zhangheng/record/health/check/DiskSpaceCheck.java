package cn.zhangheng.record.health.check;

import cn.zhangheng.record.alert.AlertLevel;
import cn.zhangheng.record.bean.Setting;
import cn.zhangheng.record.health.HealthSnapshot;
import cn.zhangheng.record.health.RoomHealthCheck;
import cn.zhangheng.record.health.RoomHealthContext;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: 录制盘空间检查：低于阈值 WARN，不足 1GB 升级为 ERROR。
 */
public class DiskSpaceCheck implements RoomHealthCheck {

    private static final long GB = 1024L * 1024 * 1024;

    @Override
    public String code() {
        return "disk";
    }

    @Override
    public boolean enabled(Setting setting) {
        return setting.isRecordHealthEnabled();
    }

    @Override
    public int intervalSeconds(Setting setting) {
        return setting.getRecordHealthIntervalSec();
    }

    @Override
    public void check(RoomHealthContext context) {
        HealthSnapshot snapshot = context.getSnapshot();
        if (snapshot == null || !snapshot.isLiving()) {
            return;
        }
        Setting setting = context.getSetting();
        long free = snapshot.getDiskFreeBytes();
        long threshold = Math.max(0, setting.getRecordHealthDiskFreeGb()) * GB;
        if (free < 0 || threshold <= 0 || free >= threshold) {
            return;
        }
        boolean critical = free < GB;
        String room = snapshot.displayName();
        context.alertSystem(critical ? AlertLevel.ERROR : AlertLevel.WARN,
                critical ? "disk-critical" : "disk-low",
                (critical ? "录制盘空间严重不足 · " : "录制盘空间不足 · ") + room,
                "录制目录剩余空间：" + com.zhangheng.file.FileUtil.fileSizeStr(free) + "\n"
                        + "目录：" + (snapshot.getSaveFilePath() == null ? "-" : snapshot.getSaveFilePath()) + "\n"
                        + (critical ? "已不足 1GB，录制很可能随时中断，请立即清理。" : "低于阈值 "
                        + setting.getRecordHealthDiskFreeGb() + "GB，建议尽快清理。"));
    }
}
