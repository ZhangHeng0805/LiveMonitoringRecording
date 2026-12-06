package cn.zhangheng.storage;

import lombok.Data;

import java.io.File;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: 存储配置：数据库位置、采样间隔、保留天数
 */
@Data
public class StorageConfig {

    /** 是否开启场次与指标持久化，关闭后所有埋点方法直接空转 */
    private boolean enabled = true;

    /** 数据库文件路径，相对路径按 user.dir 解析 */
    private String dbPath = "data/live-storage.db";

    /** 指标采样最小间隔（秒），监听周期再短也不会把库写爆 */
    private int sampleIntervalSec = 30;

    /** 指标保留天数，<=0 表示永久保留 */
    private int retentionDays = 180;

    /** SQLite busy_timeout，单位毫秒 */
    private int busyTimeoutMs = 5000;

    public static StorageConfig defaults() {
        return new StorageConfig();
    }

    /**
     * 解析出数据库文件：相对路径基于工作目录，避免依赖启动脚本的 cwd
     */
    public File resolveDbFile() {
        File file = new File(dbPath == null ? "data/live-storage.db" : dbPath.trim());
        if (!file.isAbsolute()) {
            file = new File(System.getProperty("user.dir"), file.getPath());
        }
        return file;
    }
}
