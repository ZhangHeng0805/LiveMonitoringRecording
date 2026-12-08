package cn.zhangheng.record.health;

import cn.zhangheng.record.alert.AlertLevel;
import cn.zhangheng.record.alert.AlertService;
import cn.zhangheng.record.bean.Setting;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: 一次检查的上下文：同一房间的当前快照、配置、告警出口与自愈动作。
 * 规则只依赖它，拿不到 Room / Recorder / 播放器，保证检查线程不会被业务对象拖住。
 */
public final class RoomHealthContext {

    private final HealthSnapshot snapshot;
    private final Setting setting;
    private final AlertService alert;
    private final RoomHealthProbe probe;
    private final long now;

    public RoomHealthContext(HealthSnapshot snapshot, Setting setting, AlertService alert,
                             RoomHealthProbe probe, long now) {
        this.snapshot = snapshot;
        this.setting = setting;
        this.alert = alert;
        this.probe = probe;
        this.now = now;
    }

    public HealthSnapshot getSnapshot() {
        return snapshot;
    }

    public Setting getSetting() {
        return setting;
    }

    /**
     * 当前检查时刻（同一轮内所有规则共用一个时间基准）
     */
    public long getNow() {
        return now;
    }

    /**
     * 推一条监听类告警，房间键自动带上
     */
    public void alert(AlertLevel level, String code, String title, String content) {
        if (alert == null || snapshot == null) {
            return;
        }
        alert.send(level, AlertService.MONITOR_CATEGORY, code, title, content, snapshot.getRoomKey());
    }

    /**
     * 推一条系统类告警（磁盘等与直播无关的资源问题）
     */
    public void alertSystem(AlertLevel level, String code, String title, String content) {
        if (alert == null || snapshot == null) {
            return;
        }
        alert.send(level, AlertService.SYSTEM_CATEGORY, code, title, content, snapshot.getRoomKey());
    }

    /**
     * 请求重启录制（由监听器在后台线程执行，不阻塞检查）
     */
    public void restartRecording() {
        if (probe != null) {
            probe.restartRecording();
        }
    }

    /**
     * 请求重连弹幕（同上，后台线程执行）
     */
    public void restartDanmaku() {
        if (probe != null) {
            probe.restartDanmaku();
        }
    }
}
