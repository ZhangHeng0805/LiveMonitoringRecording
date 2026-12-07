package cn.zhangheng.lmr.bean;

import cn.zhangheng.lmr.Main;
import lombok.Data;

import java.nio.file.Path;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/05/11 星期一 17:56
 * @version: 1.0
 * @description:
 */
@Data
public class RoomFileModel {
    private String id;
    private Path filePath;
    // 会被监听线程写入、HTTP 线程读取：必须保证可见性，否则页面/停止/删除可能读到不同的旧值
    private volatile long startTime;
    private volatile long endTime;
    private Main main;
    private volatile boolean isRunning;
    /** 是否已完成收尾。防止接口主动停止时的收尾，与监听线程退出后的 finally 收尾重复执行 */
    private volatile boolean ended;

    public void setStartTime() {
        this.startTime = System.currentTimeMillis();
        isRunning = true;
    }

    public void setEndTime() {
        this.endTime = System.currentTimeMillis();
        isRunning = false;
    }
}
