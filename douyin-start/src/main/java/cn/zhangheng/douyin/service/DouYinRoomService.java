package cn.zhangheng.douyin.service;

import cn.zhangheng.douyin.browser.DouYinAccountPool;
import cn.zhangheng.record.health.DanmakuHealthSnapshot;
import cn.zhangheng.record.service.RoomService;
import cn.zhangheng.douyin.bean.DouYinRoom;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/05/11 星期日 03:01
 * @version: 1.0
 * @description:
 */
public class DouYinRoomService extends RoomService<DouYinRoom> {

    private final DouYinDataService dataService;
    private final DouYinSubtitleService subtitleService;


    public DouYinRoomService(DouYinRoom room) {
        super(room);
        this.dataService = new DouYinDataService(room);
        this.subtitleService = new DouYinSubtitleService(room);
    }


    @Override
    protected boolean refresh(boolean force) {
        long start = System.currentTimeMillis();
        boolean ok = dataService.refresh(force);
        // 抖音内部会吞掉接口异常，这里把这一轮新产生的失败原因补交给监听健康检查
        String error = dataService.getLastErrorAfter(start);
        if (error != null) {
            markRefreshFailure(error);
        }
        return ok;
    }

    @Override
    public void startSubtitle() {
        subtitleService.startSubtitle();
    }

    /**
     * 手动开启弹幕录制：不改房间设置，仅本次直播内生效
     */
    @Override
    public void forceStartSubtitle() {
        subtitleService.startSubtitle(true);
    }

    @Override
    public void stopSubtitle() {
        subtitleService.stopSubtitle();
    }

    @Override
    public boolean isOpenSubtitle() {
        return subtitleService.isRunning();
    }

    @Override
    public java.nio.file.Path danmakuLogPath() {
        return subtitleService.getChatLogPath();
    }

    @Override
    public DanmakuHealthSnapshot danmakuHealth() {
        return subtitleService.health();
    }

    @Override
    public void restartDanmakuConnection() {
        subtitleService.restartConnection();
    }

    /**
     * 监听结束：弹幕线程先停（内部会释放账号租约），再兜底释放一次，
     * 保证下播、手动停监听这些路径都不会把账号永久占住。
     */
    @Override
    public void onMonitorStop() {
        try {
            subtitleService.stopSubtitle();
        } finally {
            DouYinAccountPool.releaseFor(room);
        }
    }
}
