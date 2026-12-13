package cn.zhangheng.record.service;

import cn.zhangheng.common.jmx.JmxAttribute;
import cn.zhangheng.common.jmx.JmxOperation;
import cn.zhangheng.common.jmx.JmxRegisterUtil;
import cn.zhangheng.common.setting.ConfigKit;
import cn.zhangheng.record.alert.AlertService;
import cn.zhangheng.record.bean.Room;
import cn.zhangheng.record.bean.Setting;
import cn.zhangheng.record.bean.Task;
import cn.zhangheng.record.health.DanmakuHealthSnapshot;
import cn.zhangheng.record.health.RefreshHealthSnapshot;
import cn.zhangheng.record.health.RiskControlMonitor;
import com.zhangheng.util.RandomUtil;
import com.zhangheng.util.ThrowableUtil;
import com.zhangheng.util.TimeUtil;
import lombok.Getter;
import lombok.Setter;

import javax.management.ObjectName;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/05/26 星期一 21:33
 * @version: 1.0
 * @description: 直播监听
 */
public abstract class RoomMonitor<R extends Room, S extends RoomService<R>> extends Task {
    @Getter
    private State state;
    @Getter
    private final R room;
    private final S roomService;
    @Setter
    private RoomListener<R> listener = null;
    // 用于保存任务所在的工作线程
    private volatile Thread workerThread = null;
    // 下一次监听周期是否强制刷新（画质切换校验等场景用，避免同一周期内重复拉流）
    private volatile boolean forceNextRefresh = false;
    // ========== MBean 注册 ==========
    private ObjectName mbeanObjectName, mbeanRoomName;

    public RoomMonitor(R room) {
        this.room = room;
        roomService = getRoomService(room);
        state = State.NOT_LIVING;
        // 风控暂停/降频要能主动告警：冷却表与统计都是进程级的，这里注入的只是「推给谁」。
        // 告警渠道走全局 Setting（房间级 RoomSetting 只是配置投影，不含渠道信息）
        try {
            RiskControlMonitor.installAlert(new AlertService(ConfigKit.get(Setting.class)));
        } catch (Exception e) {
            log.debug("风控告警出口初始化失败（不影响监听）：{}", e.getMessage());
        }
    }

    protected abstract S getRoomService(R room);

    public synchronized void refresh(boolean force) {
        roomService.getRoomData(force);
    }

    /**
     * 请求下一次监听周期使用 refresh(true) 强制刷新。
     * 供画质切换校验等场景使用：不在 onProgress 里追加刷新，而是把下一轮的常规刷新升级为强制刷新，
     * 避免同一周期内刷新两次。
     */
    public void requestForceNextRefresh() {
        forceNextRefresh = true;
    }

    @JmxOperation(desc = "开始弹幕记录")
    public void startSubtitle() {
        roomService.startSubtitle();
    }

    /**
     * 手动开启弹幕记录：不改房间设置，仅本次直播内生效
     */
    public void forceStartSubtitle() {
        roomService.forceStartSubtitle();
    }

    @JmxOperation(desc = "停止弹幕记录")
    public void stopSubtitle() {
        roomService.stopSubtitle();
    }

    /**
     * 本场弹幕聊天日志路径；没开弹幕或平台不支持时返回 null。
     * 录制裁切出多个视频后，按这个日志给每个视频单独生成字幕。
     */
    public java.nio.file.Path danmakuLogPath() {
        return roomService.danmakuLogPath();
    }

    /**
     * 弹幕连接健康状态（供健康检查器读取，null 表示平台不支持或本场未开启）
     */
    public DanmakuHealthSnapshot danmakuHealth() {
        return roomService.danmakuHealth();
    }

    /**
     * 监听刷新健康统计（每次 refresh 后更新）
     */
    public RefreshHealthSnapshot refreshHealth() {
        return roomService.refreshHealth();
    }

    /**
     * 弹幕连接假死时由健康检查器触发重连
     */
    public void restartDanmakuConnection() {
        roomService.restartDanmakuConnection();
    }

    @JmxAttribute(name = "RefreshCount", desc = "刷新次数")
    public int getRefreshCount() {
        return roomService.getRefreshCount();
    }

    @JmxAttribute(name = "RoomName", desc = "直播间名称")
    public String getRoomName() {
        return room.getNickname();
    }

    @JmxAttribute(name = "RoomUrl", desc = "直播间地址")
    public String getRoomUrl() {
        return room.getRoomUrl();
    }

    @JmxAttribute(name = "RoomPlatform", desc = "直播间平台")
    public String getRoomPlatform() {
        return room.getPlatform().getName();
    }

    @JmxAttribute(name = "RefreshTime", desc = "直播间刷新时间")
    public String getRefreshTime() {
        return TimeUtil.toTime(room.getUpdateTime());
    }

    @JmxAttribute(name = "IsLiving", desc = "直播间是否开启直播")
    public boolean getIsLiving() {
        return room.isLiving();
    }

    @JmxAttribute(name = "IsOpenSubtitle", desc = "直播间是否开启弹幕记录")
    public boolean getIsOpenSubtitle() {
        return roomService.isOpenSubtitle();
    }

    @Override
    public void run(boolean isAsync) throws ExecutionException {
        //取池与提交在 Task 内原子完成；池已关闭时按原始工厂重建，不丢失线程命名与异常处理器
        // 先置为运行中再提交：worker 还没被线程池调度时 isRunning 仍是 false，
        // 调用方的等待循环会误判“任务已结束”而立刻重复提交，导致同一房间反复 onStart、日志刷屏
        isRunning.set(true);
        Future<?> future = submit(() -> {
            Thread.currentThread().setName(room.getNickname() + "-monitor-" + room.getPlatform().name());
            workerThread = Thread.currentThread();
            if (!room.isLiving()) {
                state = State.NOT_LIVING;
                //未开播
                if (listener != null) {
                    listener.onChange(state, room);
                }
                do {
                    if (!awaitNextRound()) {
                        continue;
                    }
                    // 轮次边界交给风控统计判断「这一轮是否被拦」，异常也要报一轮，否则窗口样本会缺口
                    long roundStart = System.currentTimeMillis();
                    try {
                        refresh(false);
                    } catch (Exception e) {
                        log.error("直播监听刷新异常：{}", ThrowableUtil.getAllCauseMessage(e));
                    } finally {
                        RiskControlMonitor.finishRound(room.getRoomKey(), room.getPlatform(), roundStart);
                    }
                } while (isRunning() && !room.isLiving());
            }
            if (room.isLiving()) {
                state = State.LIVING;
                //已开播
                if (listener != null) {
                    listener.onChange(state, room);
                }
                do {
                    if (!awaitNextRound()) {
                        continue;
                    }
                    long roundStart = System.currentTimeMillis();
                    try {
                        // 下一轮被请求强制刷新时用 refresh(true)，否则保持原有的随机强制策略
                        boolean forceRefresh = forceNextRefresh;
                        forceNextRefresh = false;
                        refresh(forceRefresh || RandomUtil.randomBoolean());
                    } catch (Exception e) {
                        log.error("直播监听刷新异常：{}", ThrowableUtil.getAllCauseMessage(e));
                    }
                    // 下播复检一次：开播/下播瞬间接口可能瞬时返回“未开播”，单次判定就结束监听
                    // 会被 isLoop 立刻重启，变成“下播→再开播”的重复通知；这里只复检一次，仍为未开播才结束
                    if (!room.isLiving()) {
                        log.info("直播间疑似下播，立即复检一次：{}", room.getNickname());
                        try {
                            refresh(true);
                        } catch (Exception e) {
                            log.error("下播复检异常，维持当前状态：{}", ThrowableUtil.getAllCauseMessage(e));
                        }
                        if (room.isLiving()) {
                            log.info("下播复检后仍在直播，继续监听：{}", room.getNickname());
                        }
                    }
//                    if (RandomUtil.randomBoolean()) {
//                        //模拟下播
//                        room.setLiving(false);
//                    }
                    if (room.isLiving() && listener != null) {
                        listener.onProgress(room);
                    }
                    // 一轮的最终结果（含下播复检那次强制刷新）交给风控统计：没被拦就清零连续分
                    RiskControlMonitor.finishRound(room.getRoomKey(), room.getPlatform(), roundStart);
                } while (isRunning() && room.isLiving());
            }
            //直播结束，结束监听
            state = State.END;
            isRunning.set(false);
            releaseRoomResources();
            if (listener != null) {
                listener.onStop();
            }
        });
        //开始监听
        if (listener != null) {
            listener.onStart();
        }
        if (!isAsync) {
            // 带超时轮询，不再无限等 worker：worker 里若有没设超时的网络 IO，stop() 之后主线程也要能及时返回，
            // 监听状态才能落到 END，页面才不会永远显示"运行中"、也才能重新启动
            try {
                while (!future.isDone() && isRunning()) {
                    try {
                        future.get(1, TimeUnit.SECONDS);
                    } catch (TimeoutException ignored) {
                        // 每秒醒来一次，检查运行标记
                    }
                }
            } catch (ExecutionException e) {
                log.error("直播间监听任务异常：" + ThrowableUtil.getAllCauseMessage(e));
            } catch (CancellationException ignored) {
                // 线程池 shutdownNow 后任务被取消，属于正常停止流程
            } catch (InterruptedException e) {
                log.error("直播间监听主任务中断：" + ThrowableUtil.getAllCauseMessage(e));
                Thread.currentThread().interrupt();
            } finally {
                isRunning.set(false);
            }
        }
        //此处不释放线程池：监听循环下一轮 run() 会复用同一条 worker 线程，
        //池只在 stop() 中释放，避免旧线程还没退出就新建池导致同一直播间双线程刷新
    }

    @JmxOperation(desc = "直播间立即刷新")
    public void nowRefresh() {
        refresh(true);
        workerThread.interrupt();
    }

    @Override
    public void stop(boolean force) {
        state = State.END;
        super.stop(force);
        releaseRoomResources();
    }

    /**
     * 等下一轮：先看这个房间是否在风控暂停里，再按「配置值 + 抖动」睡。
     * <p>
     * 命中验证码/空内容后继续按原节奏敲只会把平台彻底惹毛，所以暂停期内直接跳过本轮请求，
     * 每 15 秒醒一次看冷却是否结束；进程级降频时本轮间隔再 ×2。
     *
     * @return false 表示本轮被跳过（不刷新），调用方直接进入下一轮判断
     */
    private boolean awaitNextRound() {
        RiskControlMonitor.Gate gate = RiskControlMonitor.gate(room.getRoomKey());
        if (gate.isSkip()) {
            log.warn("直播间[{}]风控暂停中（{}），本轮跳过刷新，剩余 {} 秒",
                    room.getId(), gate.getReason(), gate.getRemainSec());
            sleepQuietly(Math.min(15L, Math.max(1L, gate.getRemainSec())));
            return false;
        }
        sleepQuietly(nextDelaySec());
        return true;
    }

    /** 本轮间隔：配置值 +0~20% 抖动，所属平台被风控降频时再乘倍率 */
    private long nextDelaySec() {
        double factor = RiskControlMonitor.slowdownFactor(room.getPlatform());
        long base = jitteredDelaySec();
        return factor <= 1.0 ? base : Math.round(base * factor);
    }

    private void sleepQuietly(long seconds) {
        try {
            TimeUnit.SECONDS.sleep(seconds);
        } catch (InterruptedException ignored) {
            // 停止监听/立即刷新会打断 sleep，回到循环条件判断即可
        }
    }

    /**
     * 本轮轮询间隔：配置值 +0~20% 随机抖动（只会变慢，不会比配置更密）。
     * <p>
     * 以前是固定 sleep，同时启动的房间相位长期一致，每分钟会出现两三个「所有房间一起发请求」的尖峰；
     * 风控看的是短时间窗口内的请求密度，脉冲比均匀更容易被判成机器。抖动后各房间自然错峰。
     */
    private long jitteredDelaySec() {
        int base = Math.max(1, room.getSetting().getDelayIntervalSec());
        int span = Math.max(1, base / 5);
        return base + RandomUtil.randomInt(span + 1);
    }

    /**
     * 归还本房间占用的进程级资源（抖音账号租约等）。
     * 下播收尾、手动停监听都要走这里，且必须能重复调用。
     */
    private void releaseRoomResources() {
        try {
            roomService.onMonitorStop();
        } catch (Throwable e) {
            log.warn("监听结束时释放房间资源失败：{}", ThrowableUtil.getAllCauseMessage(e));
        }
    }


    public enum State {
        NOT_LIVING,
        LIVING,
        END,
        ;
    }

    public interface RoomListener<R extends Room> {
        //开始监听
        void onStart();

        //监听结束
        void onStop();

        //直播间状态改变（未开播/已开播）
        void onChange(State state, R room);

        //开播时的直播间信息（根据delayIntervalSec设置的频率回调）
        void onProgress(R room);
    }

    // JMX MBean 注册
    public void registerMBean() {
        String name = room.getPlatform().getName() + "-" + room.getNickname();
        try {
            mbeanRoomName = JmxRegisterUtil.register(room, "Room", "name", name);
            mbeanObjectName =JmxRegisterUtil.register(this, "RoomMonitor","name", name);
        } catch (Exception e) {
            log.error("JMX MBean注册失败[{}]", name, e);
        }
    }

    // JMX注销（销毁时调用）
    public void unregisterMBean() {
        try {
            JmxRegisterUtil.unregister(mbeanObjectName);
            JmxRegisterUtil.unregister(mbeanRoomName);
        } catch (Exception e) {
            log.error("JMX注销异常[{}]", mbeanObjectName.getCanonicalName(), e);
        }
        // 置空，防止重复注销
        mbeanObjectName = null;
        mbeanRoomName = null;
    }
}
