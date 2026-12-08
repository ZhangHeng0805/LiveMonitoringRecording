package cn.zhangheng.record.util;

import cn.hutool.core.util.StrUtil;
import cn.zhangheng.common.setting.ConfigKit;
import cn.zhangheng.record.bean.Constant;
import cn.zhangheng.record.bean.Room;
import cn.zhangheng.record.bean.Setting;
import com.zhangheng.file.FileUtil;
import com.zhangheng.util.TimeUtil;

import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/07/07 星期二 11:26
 * @version: 1.0
 * @description:
 */
public class RoomUtils {

    /**
     * 录制文件根目录：优先取配置 record.saveDir（相对路径按程序目录解析），
     * 未配置或读取失败时退回默认的「【星曦向荣】直播监听工具」。
     * 返回绝对路径，避免调用方再拼接 user.dir 时把绝对路径拼坏。
     */
    public static Path getRecordRoot() {
        String dir = null;
        try {
            Setting setting = ConfigKit.get(Setting.class);
            dir = setting == null ? null : setting.getRecordSaveDir();
        } catch (Throwable ignored) {
            // 配置尚未初始化时不阻断录制
        }
        if (StrUtil.isBlank(dir)) {
            dir = Constant.Application;
        }
        // properties 文件里反斜杠是转义符，用户写 D:\直播录屏 会被解析成 D:直播录屏，这里补一次修正
        String raw = dir.trim().replace('\\', '/');
        if (raw.matches("^[A-Za-z]:[^/].*")) {
            raw = raw.substring(0, 2) + '/' + raw.substring(2);
        }
        Path home = Paths.get(System.getProperty("user.dir", "."));
        Path path = Paths.get(raw);
        return (path.isAbsolute() ? path : home.resolve(path)).normalize();
    }

    public static String getBasePathStr(Room room) {
        return getRecordRoot().toString() + "/" + room.getPlatform().getName() + "/"
                + FileUtil.filterFileName(room.getNickname()) + "[" + room.getId() + "]";
    }


    public static String getBaseSavePathStr(Room room) {
        if (room.getStartTime() != null) {
            String nowTime = TimeUtil.toTime(room.getStartTime(), "yyyy-MM-dd");
            return getBasePathStr(room) + "/" + nowTime;
        } else {
            return getBasePathStr(room);
        }
    }
}
