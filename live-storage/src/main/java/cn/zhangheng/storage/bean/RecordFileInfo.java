package cn.zhangheng.storage.bean;

import lombok.Data;

import java.text.SimpleDateFormat;
import java.util.Date;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: 录制产物：一场直播可能被画质切换/断流拆成多个文件
 */
@Data
public class RecordFileInfo {

    private long id;
    private Long sessionId;
    private String roomId;
    private String filePath;
    private String fileName;
    private Long sizeBytes;
    private Long durationMs;
    /** 录制时使用的清晰度档位 */
    private String definition;
    private long createdAt;

    public String getCreatedAtStr() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(createdAt));
    }

    public String getSizeStr() {
        long size = sizeBytes == null ? 0 : sizeBytes;
        if (size <= 0) {
            return "0 B";
        }
        String[] units = {"B", "KB", "MB", "GB", "TB"};
        int idx = 0;
        double value = size;
        while (value >= 1024 && idx < units.length - 1) {
            value /= 1024;
            idx++;
        }
        return String.format("%.1f %s", value, units[idx]);
    }
}
