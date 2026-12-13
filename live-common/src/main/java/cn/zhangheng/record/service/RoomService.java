package cn.zhangheng.record.service;

import cn.zhangheng.record.bean.Room;
import cn.zhangheng.record.health.DanmakuHealthSnapshot;
import cn.zhangheng.record.health.RefreshHealthRecorder;
import cn.zhangheng.record.health.RefreshHealthSnapshot;
import com.zhangheng.util.ThrowableUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Date;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/05/26 星期一 21:37
 * @version: 1.0
 * @description: 直播间刷新抽象类
 */
public abstract class RoomService<T extends Room> {
    protected final Logger log = LoggerFactory.getLogger(getClass());
    protected final T room;
    protected final AtomicInteger refreshCounter = new AtomicInteger(0);
    /** 每次刷新的成败与失败原因统计，供监听健康检查读取 */
    private final RefreshHealthRecorder refreshHealthRecorder = new RefreshHealthRecorder();

    public int getRefreshCount() {
        return refreshCounter.get();
    }

    protected RoomService(T room) {
        this.room = room;
        //注意：子类调用super()方法后，需要调用refresh方法初始化room对象
    }

    /**
     * 刷新直播间数据，并把本轮成败、耗时、失败原因记进健康统计。
     * 平台内部吞掉异常时可用 {@link #markRefreshFailure(String)} 补充原因。
     */
    public void getRoomData(boolean forceRefresh) {
        long start = System.currentTimeMillis();
        Date before = room.getUpdateTime();
        refreshHealthRecorder.onAttempt();
        boolean updated;
        try {
            updated = refresh(forceRefresh);
            if (updated) {
                room.setUpdateTime(new Date());
            }
        } catch (RuntimeException e) {
            refreshHealthRecorder.onFinish(false, ThrowableUtil.getAllCauseMessage(e),
                    System.currentTimeMillis() - start);
            throw e;
        } catch (Error e) {
            refreshHealthRecorder.onFinish(false, "刷新过程出现严重错误：" + e,
                    System.currentTimeMillis() - start);
            throw e;
        } finally {
            refreshCounter.incrementAndGet();
        }
        // 各平台约定不同：有的用返回值表示成功，有的只更新 room.updateTime，两者取其一即算成功
        Date after = room.getUpdateTime();
        boolean dataUpdated = updated || (after != null && !after.equals(before));
        refreshHealthRecorder.onFinish(dataUpdated, null, System.currentTimeMillis() - start);
    }

    /**
     * 监听刷新健康统计（只读快照）
     */
    public RefreshHealthSnapshot refreshHealth() {
        return refreshHealthRecorder.snapshot();
    }

    /**
     * 平台内部已经吞掉异常、但仍要告诉健康检查失败原因时调用
     */
    protected void markRefreshFailure(String reason) {
        refreshHealthRecorder.markFailure(reason);
    }

    /**
     * 刷新直播间数据
     *
     * @param force 是否强制更新直播流信息
     */
    protected abstract boolean refresh(boolean force);

    /**
     * 开始直播弹幕功能
     */
    public abstract void startSubtitle();

    /**
     * 手动开启直播弹幕：不改房间设置，仅本次直播内生效。
     * 默认等同于 startSubtitle，支持的平台可覆写为忽略配置开关的强制开启。
     */
    public void forceStartSubtitle() {
        startSubtitle();
    }

    /**
     * 停止直播弹幕功能
     */
    public abstract void stopSubtitle();

    /**
     * 是否开启直播弹幕
     * @return
     */
    public abstract boolean isOpenSubtitle();

    /**
     * 本场弹幕聊天日志路径；未开启弹幕、已关闭或平台不支持时返回 null。
     * 录制分段结束后用它给每个视频单独切一份字幕。
     */
    public java.nio.file.Path danmakuLogPath() {
        return null;
    }

    /**
     * 弹幕连接健康状态：平台不支持或本场还没开启弹幕时返回 null。
     * 返回的对象只做内存读取，不能阻塞健康检查线程。
     */
    public DanmakuHealthSnapshot danmakuHealth() {
        return null;
    }

    /**
     * 弹幕连接假死时的自愈动作：WebSocket 平台断开重连，轮询平台重新拉起轮询。
     * 默认不处理，平台按需覆写。
     */
    public void restartDanmakuConnection() {
    }

    /**
     * 监听结束（下播收尾、手动停止监听、进程退出）时的统一清理点。
     * 平台持有的独占资源（如抖音账号租约）必须在这里归还，否则进程内会一直显示被占用。
     * 默认不处理，平台按需覆写；实现必须可重复调用。
     */
    public void onMonitorStop() {
    }

}
