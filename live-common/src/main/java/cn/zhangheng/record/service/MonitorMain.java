package cn.zhangheng.record.service;

import cn.hutool.json.JSONUtil;
import cn.zhangheng.common.policy.count.AppendCountPolicy;
import cn.zhangheng.common.policy.count.CountPolicy;
import cn.zhangheng.common.policy.count.ExponentialCountPolicy;
import cn.zhangheng.common.policy.count.FixedCountPolicy;
import cn.zhangheng.common.util.FileTrashUtil;
import cn.zhangheng.common.util.TimeSleepUtil;
import cn.zhangheng.record.activation.TrialState;
import cn.zhangheng.record.alert.AlertLevel;
import cn.zhangheng.record.alert.AlertService;
import cn.zhangheng.record.bean.Constant;
import cn.zhangheng.record.bean.Room;
import cn.zhangheng.record.bean.Setting;
import cn.zhangheng.record.bean.enums.MonitorStatus;
import cn.zhangheng.record.bean.enums.RecordQuality;
import cn.zhangheng.record.bean.enums.RunMode;
import cn.zhangheng.record.health.DanmakuHealthSnapshot;
import cn.zhangheng.record.health.HealthSnapshot;
import cn.zhangheng.record.health.RefreshHealthSnapshot;
import cn.zhangheng.record.health.RoomHealthMonitor;
import cn.zhangheng.record.health.RoomHealthProbe;
import cn.zhangheng.record.record.Recorder;
import cn.zhangheng.record.record.RecorderTask;
import cn.zhangheng.record.subtitle.VideoSubtitleWriter;
import cn.zhangheng.record.util.LogUtil;
import cn.zhangheng.record.util.NotificationUtil;
import cn.zhangheng.record.util.RoomUtils;
import cn.zhangheng.record.util.TrayIconUtil;
import cn.zhangheng.record.video.FlvToMp4;
import cn.zhangheng.record.video.FlvTranscodeQueue;
import com.zhangheng.file.FileUtil;
import com.zhangheng.util.EncryptUtil;
import com.zhangheng.util.ThrowableUtil;
import lombok.Getter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.event.ActionEvent;
import java.io.File;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static cn.zhangheng.record.util.TrayIconUtil.openDirectory;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/05/26 星期一 05:58
 * @version: 1.0
 * @description: 监听核心
 */
public abstract class MonitorMain<R extends Room, M extends RoomMonitor<R, ?>> {
    protected final Logger log = LoggerFactory.getLogger(getClass());

    protected final TrayIconUtil trayIconUtil;
    @Getter
    protected final Setting setting;
    @Getter
    protected volatile Recorder recorder;
    @Getter
    protected volatile MonitorStatus status = MonitorStatus.READY;
    @Getter
    private M roomMonitor;
    @Getter
    private boolean isAutoRecord;

    /**
     * 设置自动录制：打开时同步录制开关，保证中途开启后开播能自动录；
     * 关闭时只改自动录制标记，已经在手动录的场次不强行中断
     */
    public void setAutoRecord(boolean autoRecord) {
        this.isAutoRecord = autoRecord;
        if (autoRecord) {
            recordFlag.set(true);
        }
    }

    protected RecorderTask recorderTask;
    /**
     * 录制启动互斥：进度回调、录制结束回调、面板操作可能同时要求启动录制，
     * 没有这个锁会出现多个录制器互相 stop、结束回调又触发新的启动，形成反复重启
     */
    private final Object recordLock = new Object();
    /** 是否已有录制启动任务在排队，true 时其它回调的启动请求直接忽略 */
    private volatile boolean recordStartPending = false;
    /** 上次录制启动失败时间，失败后短暂退避，避免每秒重试刷日志 */
    private volatile long lastRecordFailMs = 0L;
    /**
     * 画质切换确认次数：候选清晰度要连续这么多个监听周期（每轮 delayIntervalSec 后一次 refresh(true)）都一致才真正切换，
     * 避免抖音实时码率/档位抖动（例如原画、蓝光来回出现）导致录制反复重启、切成多个文件
     */
    private static final int QUALITY_SWITCH_CONFIRM_COUNT = 3;
    /**
     * 不支持分段的录制器（FFmpegFlvRecorder）单文件上限：超过就停掉重开一个新文件。
     * 会自己分段的录制器读 {@link Recorder#getSegmentLimitBytes()}，不受这里影响。
     */
    private static final long MAX_SINGLE_FILE_BYTES = 15L * 1024 * 1024 * 1024;
    /** 当前观察中的候选清晰度 */
    private volatile String pendingDefinition;
    /** 候选清晰度已连续确认一致的次数 */
    private volatile int pendingDefinitionCount = 0;
    /** 上次启动录制时用户选择的画质档位，用户改档时立即切换、不走复验 */
    private volatile RecordQuality appliedQuality;
    protected AtomicBoolean isRunning = new AtomicBoolean(true);
    /** 录制开关：默认关闭，由自动录制/面板手动开录显式打开，避免未开自动录制时被回调误触发 */
    protected AtomicBoolean recordFlag = new AtomicBoolean(false);
    @Getter
    protected R room;
    /** 本房间最近一次提交的转码任务：只用于停止监听时判断「真在转码」要不要等，排队中的不阻塞 */
    private volatile Future<?> transcodeFuture;
    /**
     * 本次录制开始时所在的场次 id。
     * 转码（尤其大文件）可能在下播收尾之后才结束，那时内存里的当前场次已清空，
     * 必须靠这个快照把产物挂回正确的场次，否则历史详情里查不到录像。
     */
    private volatile long recordSessionId;
    /**
     * 本次录制的弹幕日志快照：下播收尾时会先关弹幕再把日志置空，
     * 而录制文件往往晚一点才写完，必须在开录时就把路径记下来，否则切不出分段字幕。
     */
    private volatile Path recordDanmakuLog;
    private final CountPolicy monitorRetryPolicy = new AppendCountPolicy(1, 1, 10);
    private final AppendCountPolicy recordRetryPolicy = new AppendCountPolicy(1, 1, 10);
    private final FixedCountPolicy recorderWaitPolicy = new FixedCountPolicy(500);
    private final AtomicBoolean isForceStop = new AtomicBoolean(false);//是否强制停止
    /** 录制异常时间戳（只保留最近一段时间的，用于健康检查判断「反复异常」） */
    private final ConcurrentLinkedDeque<Long> recordErrorTimes = new ConcurrentLinkedDeque<>();
    /** 本房间的告警出口，首次使用时按当前 Setting 创建 */
    private volatile AlertService alertService;
    /** 本房间的健康探针，start 时注册、退出时注销 */
    private volatile RoomHealthProbe healthProbe;

    public boolean getIsRunning() {
        return isRunning.get();
    }

    public void setIsForceStop(boolean is) {
        isForceStop.set(is);
    }

    public boolean getIsForceStop() {
        return isForceStop.get();
    }

    /**
     * 告警出口：懒创建，绑定当前房间的 Setting（房间级息知地址与全局渠道各推各的）
     */
    protected AlertService alertService() {
        AlertService service = alertService;
        if (service == null) {
            synchronized (this) {
                service = alertService;
                if (service == null) {
                    service = new AlertService(setting);
                    alertService = service;
                }
            }
        }
        return service;
    }

    /**
     * 告警冷却作用域：平台:房间号，与健康探针的 key 保持一致。
     * 冷却表改为进程级后必须按房间区分，否则「直播通知|live-start|」「监听通知|record-error|」
     * 这类 source 为空的告警会被所有房间共用，互相压制。
     */
    private String alertScope(R target) {
        if (target == null) {
            return null;
        }
        String platform = target.getPlatform() == null ? "" : target.getPlatform().getName();
        return platform + ":" + target.getId();
    }

    /**
     * 注册房间健康探针：状态全部从内存字段读，检查线程不会碰到播放器/浏览器
     */
    private void registerHealthProbe() {
        if (room == null || (!setting.isRecordHealthEnabled() && !setting.isDanmakuHealthEnabled()
                && !setting.isRefreshHealthEnabled())) {
            return;
        }
        RoomHealthProbe probe = new RoomHealthProbe() {
            @Override
            public String key() {
                return (room.getPlatform() == null ? "" : room.getPlatform().getName()) + ":" + room.getId();
            }

            @Override
            public HealthSnapshot snapshot() {
                return buildHealthSnapshot();
            }

            @Override
            public void restartRecording() {
                restartRecordingForHealth();
            }

            @Override
            public void restartDanmaku() {
                restartDanmakuForHealth();
            }
        };
        healthProbe = probe;
        RoomHealthMonitor.get().register(probe, setting);
    }

    private void unregisterHealthProbe() {
        RoomHealthProbe probe = healthProbe;
        healthProbe = null;
        if (probe != null) {
            RoomHealthMonitor.get().unregister(probe);
        }
    }

    private HealthSnapshot buildHealthSnapshot() {
        HealthSnapshot snapshot = new HealthSnapshot();
        snapshot.setRoomKey((room.getPlatform() == null ? "" : room.getPlatform().getName()) + ":" + room.getId());
        snapshot.setRoomName(room.getNickname());
        snapshot.setPlatform(room.getPlatform() == null ? null : room.getPlatform().getName());
        snapshot.setLiving(room.isLiving());
        snapshot.setRecordEnabled(recordFlag.get());
        snapshot.setStartPending(recordStartPending);
        Recorder current = recorder;
        snapshot.setRecorderPresent(current != null);
        snapshot.setRecorderRunning(current != null && current.isRunning());
        if (current != null) {
            // 分段录制时 saveFilePath 只是第一段，这里用当前正在写的分段
            snapshot.setSaveFilePath(current.getCurrentFilePath());
            snapshot.setSizeBytes(Math.max(0L, current.getDownloadSize()));
            snapshot.setTimeMs(Math.max(0L, current.getTimeMs()));
            snapshot.setRecorderStartMs(current.getStartTime() == null ? 0L : current.getStartTime());
        }
        snapshot.setLastErrorMs(lastRecordFailMs);
        snapshot.setRecentErrorCount(recentRecordErrorCount());
        snapshot.setDiskFreeBytes(recordDiskFreeBytes(current));
        fillDanmakuSnapshot(snapshot);
        fillRefreshSnapshot(snapshot);
        return snapshot;
    }

    /**
     * 监听刷新统计：由 RoomService 在每次 getRoomData 后更新，这里只取快照
     */
    private void fillRefreshSnapshot(HealthSnapshot snapshot) {
        M monitor = roomMonitor;
        RefreshHealthSnapshot refresh = monitor == null ? null : monitor.refreshHealth();
        if (refresh != null) {
            snapshot.setRefreshHealth(refresh);
        }
    }

    /**
     * 弹幕连接状态：由具体平台的弹幕服务给出，取不到时按「未开启」处理，不参与告警
     */
    private void fillDanmakuSnapshot(HealthSnapshot snapshot) {
        M monitor = roomMonitor;
        DanmakuHealthSnapshot danmaku = monitor == null ? null : monitor.danmakuHealth();
        if (danmaku == null) {
            snapshot.setDanmakuState("未开启");
            return;
        }
        snapshot.setDanmakuEnabled(danmaku.isEnabled());
        snapshot.setDanmakuRunning(danmaku.isRunning());
        snapshot.setDanmakuConnected(danmaku.isConnected());
        snapshot.setDanmakuConnectedSinceMs(danmaku.getConnectedSinceMs());
        snapshot.setDanmakuLastActiveMs(danmaku.getLastActiveMs());
        snapshot.setDanmakuReconnectCount(danmaku.getReconnectCount());
        snapshot.setDanmakuState(danmaku.getState());
    }

    /**
     * 统计窗口内的录制异常次数，顺手丢掉过期的时间戳，避免双端队列无限增长
     */
    private int recentRecordErrorCount() {
        long windowMs = Math.max(60, setting.getRecordHealthErrorWindowSec()) * 1000L;
        long cutoff = System.currentTimeMillis() - windowMs;
        while (true) {
            Long first = recordErrorTimes.peekFirst();
            if (first == null || first >= cutoff) {
                break;
            }
            recordErrorTimes.pollFirst();
        }
        return recordErrorTimes.size();
    }

    private void markRecordError() {
        recordErrorTimes.addLast(System.currentTimeMillis());
        if (recordErrorTimes.size() > 50) {
            recordErrorTimes.pollFirst();
        }
    }

    /**
     * 录制目录剩余空间：优先用当前文件所在目录，其次用程序目录
     */
    private long recordDiskFreeBytes(Recorder current) {
        try {
            File dir = null;
            if (current != null && current.getSaveFilePath() != null) {
                dir = new File(current.getSaveFilePath()).getParentFile();
            }
            if (dir == null || !dir.exists()) {
                // 还没产生录制文件时，用配置的录制根目录判断空间，而不是程序目录
                dir = RoomUtils.getRecordRoot().toFile();
            }
            if (!dir.exists()) {
                dir = new File(System.getProperty("user.dir"));
            }
            return dir.getUsableSpace();
        } catch (Exception e) {
            return -1L;
        }
    }

    /**
     * 健康检查触发的自动重启：先停当前录制，再后台走原有启动流程。
     * 不能占用检查线程做 refresh 之类的网络动作。
     */
    private void restartRecordingForHealth() {
        Thread thread = new Thread(() -> {
            try {
                Recorder current = recorder;
                if (current != null && current.isRunning()) {
                    current.stop(true);
                }
                if (room != null && room.isLiving() && isRunning.get() && recordFlag.get()) {
                    tryRecord(room);
                }
            } catch (Exception e) {
                log.warn("健康检查自动重启录制失败：{}", ThrowableUtil.getAllCauseMessage(e));
            }
        }, "record-health-restart");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * 健康检查触发的弹幕重连：连接客户端/拉起轮询可能阻塞（要重新抓 wss、重新鉴权），
     * 统一放后台线程做，不占用检查线程。
     */
    private void restartDanmakuForHealth() {
        Thread thread = new Thread(() -> {
            try {
                M monitor = roomMonitor;
                if (monitor != null && room != null && room.isLiving() && isRunning.get()) {
                    monitor.restartDanmakuConnection();
                }
            } catch (Exception e) {
                log.warn("健康检查自动重连弹幕失败：{}", ThrowableUtil.getAllCauseMessage(e));
            }
        }, "danmaku-health-reconnect");
        thread.setDaemon(true);
        thread.start();
    }

    public MonitorMain(Setting setting) {
        this.trayIconUtil = TrayIconUtil.getThreadInstance().get();
        trayIconUtil.setStartRecordStatue(null);
        this.setting = setting;
    }

    public void stop() {
        // 停止指令先收敛运行标记，避免 onStart/下一轮循环把状态又改回运行中
        isRunning.set(false);
        if (roomMonitor != null) {
            roomMonitor.stop(true);
        }
        status = MonitorStatus.END;
    }

    protected abstract M getRoomMonitor(R room);

    public void start(R room, boolean isRecord) {
        try {
            this.room = room;
            // 首次进入监听时初始化场次存储（配置关闭则内部直接跳过）
            SessionRecorder.storage();
            roomMonitor = getRoomMonitor(room);
            int i = 1;
            ExponentialCountPolicy policy = new ExponentialCountPolicy(2, 2, 20);
            while (getIsRunning() && room.getNickname() == null) {
                if (i > 5) {
                    throw new RuntimeException(room.getRoomUrl() + " 直播间初始化异常；获取直播间信息失败");
                }
                try {
                    roomMonitor.refresh(false);
                } catch (Exception e) {
                    // 单次刷新异常（页面结构变化、头像/昵称抽不到等）不应直接把整个监听判死，重试几轮再放弃
                    log.warn("直播间初始化刷新失败（第{}次）：{}", i, ThrowableUtil.getAllCauseMessage(e));
                }
                if (room.getNickname() != null) {
                    break;
                }
                // 首次刷新失败后才开始退避等待；被中断时直接结束启动流程，避免带着中断标记空转
                if (!TimeSleepUtil.sleepQuietly(policy, TimeUnit.SECONDS)) {
                    return;
                }
                i++;
            }
            Thread.currentThread().setName(room.getNickname() + "-main-" + room.getPlatform().name());
            isAutoRecord = isRecord;
            // 录制开关跟自动录制状态对齐：没开自动录制的房间不能因为 recordFlag 默认 true 被进度回调自动拉起录制
            recordFlag.set(isRecord);
            // 录制健康检查：从这里开始接管本房间的「启动超时 / 停滞 / 磁盘」判定
            registerHealthProbe();
            RoomMonitor.RoomListener<R> listener = getRoomListener(room);
            trayIconUtil.setClickListener(getClickListener());
            roomMonitor.setListener(listener);
            roomMonitor.registerMBean();
            while (getIsRunning()) {
                long cycleStart = System.currentTimeMillis();
                boolean cycleFailed = false;
                try {
                    status = MonitorStatus.RUNNING;
                    roomMonitor.run(false);
                } catch (Exception e) {
                    cycleFailed = true;
                    status = MonitorStatus.ERROR;
                    log.error("直播间监听出现异常: {}", ThrowableUtil.getAllCauseMessage(e), e);
                    long retryDelay = TimeSleepUtil.nextDelay(monitorRetryPolicy);
                    log.warn("直播间监听异常，{} 秒后重试", retryDelay);
                    try {
                        TimeSleepUtil.sleepSeconds(retryDelay);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                if (!cycleFailed) {
                    // 一轮监听已正常结束（下播或被停止）。是否继续监听由 ApplicationMain
                    // 按房间的 isLoop 决定，这里不要无条件重开，否则关闭循环监听的房间会再次启动
                    break;
                }
                // 监听轮次秒退时留 1 秒间隔，避免空转刷日志、反复建 worker
                long spentMs = System.currentTimeMillis() - cycleStart;
                if (getIsRunning() && spentMs < 1000) {
                    log.debug("监听轮次结束过快({}ms)，1 秒后重新进入监听", spentMs);
                    try {
                        TimeUnit.SECONDS.sleep(1);
                    } catch (InterruptedException ignored) {
                    }
                }
            }
        } finally {
            isRunning.set(false);
            status = MonitorStatus.END;
            unregisterHealthProbe();
            if (roomMonitor != null) {
                roomMonitor.unregisterMBean();
            }
            if (logUtil != null) {
                logUtil.close();
            }
        }
    }

    private LogUtil logUtil = null;
    private boolean isFliestStart;
    /**
     * 本场监听是否已经真正发过「开播」通知。
     * 只有它为 true 时，下播/监听结束才允许再发「已下播」，
     * 避免程序刚启动、房间本来就是未开播状态时误发下播。
     */
    private volatile boolean livingNotified;
    /** 本场监听是否已经发过「手动停止 / 异常退出」通知，避免停止入口重复触发 */
    private final AtomicBoolean monitorStopNotified = new AtomicBoolean(false);
    // 本次 start() 内已打印过几次“开始监听”，用于抑制重复刷屏
    private int startLogCount = 0;

    private M.RoomListener<R> getRoomListener(R room) {
        NotificationUtil notificationUtil = new NotificationUtil(setting);
        String owner = room.getPlatform().getName() + "直播间: " + room.getNickname() + " [" + room.getId() + "]";
        trayIconUtil.setPoPTitle(room.getPlatform().getName(), room.getNickname());
        isFliestStart = true;
        livingNotified = false;
        monitorStopNotified.set(false);
        startLogCount = 0;
        return new M.RoomListener<R>() {
            @Override
            public void onStart() {
                // stop() 已经发出后，可能还有一次 onStart 回调正在路上；
                // 此时不能再把运行标记重置为 true，否则页面/删除校验会误判为仍在监听
                if (!getIsRunning() || getIsForceStop()) {
                    log.debug("监听已停止，忽略本次 onStart 状态恢复");
                    return;
                }
                if (startLogCount++ == 0) {
                    log.info(Constant.Application + "开始监听! {}", owner);
                } else {
                    log.debug(Constant.Application + "重新进入监听! {}", owner);
                }
                isRunning.set(true);
                monitorRetryPolicy.reset();
                trayIconUtil.setStartLivingImage(room.isLiving());
                if (!RunMode.FILE.equals(setting.getRunMode())) {
                    trayIconUtil.setMenuVisible(trayIconUtil.getOpenMonitorMenu(), false);
                    trayIconUtil.setMenuVisible(trayIconUtil.getPlayFlvVideo(), false);
                }
            }

            @Override
            public void onStop() {
                // 收尾的任何一步异常都不能阻断“已停止”状态落地：
                // 否则 worker 已结束、页面却还显示运行中，删除时也会被 isRunning 拦住
                try {
                    statistics(logUtil, room);
                } catch (Throwable t) {
                    log.error("直播监听结束统计异常：{}", ThrowableUtil.getAllCauseMessage(t), t);
                }
                try {
                    roomMonitor.stopSubtitle();//关闭弹幕
                } catch (Throwable t) {
                    log.error("直播监听结束关闭弹幕异常：{}", ThrowableUtil.getAllCauseMessage(t), t);
                }
                try {
                    // 监听结束即场次结束，避免出现“永远进行中”的历史记录
                    SessionRecorder.close(room, "监听结束");
                } catch (Throwable t) {
                    log.error("直播监听结束关闭场次异常：{}", ThrowableUtil.getAllCauseMessage(t), t);
                }
                isRunning.set(false);
                String msg = "直播监听结束！" + owner;
                log.info(msg);
                try {
                    if (!getIsForceStop()) {
                        trayIconUtil.notifyMessage(msg);
                        if (room.isLiving()) {
                            // 监听停止时直播间还在播：不是真实下播，按“异常退出”走监听通知
                            notifyMonitorStop("monitor-stop-error", "监听异常退出");
                        } else if (livingNotified) {
                            // 真正下播：按直播通知发送，默认息知/微信只订阅这一类
                            livingNotified = false;
                            notifyLivingEvent("living-end", "已下播 · " + room.getNickname(), null);
                            notificationUtil.livingEndHandle();
                        } else {
                            // 从未成功开播就退出，同样不属于下播；按监听通知发送
                            notifyMonitorStop("monitor-stop-error", "监听异常退出");
                        }
                    }
                } catch (Throwable t) {
                    log.error("直播监听结束通知异常：{}", ThrowableUtil.getAllCauseMessage(t), t);
                } finally {
                    exit();
                }
            }

            @Override
            public void onChange(M.State state, R room) {
                log.info("\n{}", JSONUtil.toJsonPrettyStr(room));
                if (state == M.State.NOT_LIVING) {
                    //未开播
                    // 下播：把本场次收尾，下一场重新开记录
                    SessionRecorder.close(room, "下播");
                    String msg = owner + "\n未开播，直播间监听中...";
                    trayIconUtil.notifyMessage(msg);
                    trayIconUtil.setToolTip(msg);
                    trayIconUtil.setStartLivingImage(false);
                    log.info(msg);
                    // 这里只是“当前未开播”的状态快照（启动时也会走一遍），不是真实下播。
                    // 真实下播统一在 onStop 里按 room.isLiving() + livingNotified 判断，避免启动误报和重复通知。
                } else {
                    // 已开播：先切状态徽章，再处理弹幕/录制
                    trayIconUtil.setStartLivingImage(true);
                    // 开播即建场次（重复触发不会重复建）
                    SessionRecorder.open(room);
                    roomMonitor.startSubtitle();//开启弹幕功能
                    // 最多等 60 秒直播源：无限重试会让监听线程原地打转，房间状态从此不再推进
                    // 快手页面风控较严，不能像抖音/B站一样每秒刷新，改为按监听间隔重试
                    long streamRetryIntervalSec = room.getPlatform() == Room.Platform.KuaiShou
                            ? Math.min(60L, Math.max(10L, room.getSetting().getDelayIntervalSec()))
                            : 1L;
                    long waitedStreamSec = 0;
                    while (getIsRunning() && (room.getStreams() == null || room.getStreams().isEmpty())
                            && waitedStreamSec < 60) {
                        roomMonitor.refresh(true);
                        log.warn("直播已开启，未获取到直播源信息，重试中。。。");
                        if (!TimeSleepUtil.sleepSecondsQuietly(streamRetryIntervalSec)) {
                            break;
                        }
                        waitedStreamSec += streamRetryIntervalSec;
                    }
                    if (room.getStreams() == null || room.getStreams().isEmpty()) {
                        log.warn("等待直播源信息超时(60s)，本轮跳过录制与开播通知，继续监听");
                    }
                    // 超时仍拿不到直播源：不再往下走依赖 streams 的录制/通知逻辑，避免空指针把整个监听判死
                    boolean streamReady = room.getStreams() != null && !room.getStreams().isEmpty();
                    if (isAutoRecord && streamReady) {
                        ensureRecorder(room);
                    }
                    String msg = owner + "，已开始直播了！";
                    log.info(msg);
                    if (isFliestStart && streamReady) {
                        notifyLivingEvent("living-start", "开播提醒 · " + room.getNickname(), null);
                        notificationUtil.livingStartHandle();
                        isFliestStart = false;
                        livingNotified = true;
                    }
                    if (logUtil == null) {
                        logUtil = getRoomLogUtil(room);
                    }
                    if (logUtil != null) {
                        logUtil.log(msg);
                        logUtil.init(room);
                    }
                    if (isAutoRecord && streamReady) {
                        trayIconUtil.setStartRecordStatue(true);
                        // 最多等 30 秒录制器创建：创建失败时不能无限空转，也不能在下面直接空指针
                        int waitRecorderTimes = 0;
                        while (getIsRunning() && recorder == null && waitRecorderTimes++ < 60) {
                            if (!TimeSleepUtil.sleepQuietly(recorderWaitPolicy, TimeUnit.MILLISECONDS)) {
                                break;
                            }
                        }
                        if (recorder != null) {
                            msg += "\n已开启【" + recorder.getDefinition() + "】录制！";
                        } else {
                            log.warn("录制器创建超时(30s)，本轮跳过录制，继续监听");
                            msg += "\n录制器创建超时(30s)，本轮暂未录制！";
                            trayIconUtil.setStartRecordStatue(false);
                        }
                    } else {
                        msg += streamReady ? "\n未开启录制！" : "\n未获取到直播源，本轮暂未录制！";
                        trayIconUtil.setStartRecordStatue(false);
                    }
                    trayIconUtil.notifyMessage(msg);
                    trayIconUtil.setToolTip(msg);
                }
            }

            @Override
            public void onProgress(R r) {
                // 每个监听周期一条采样（内部按 storage.sampleIntervalSec 节流），
                // 这里的 room 刚被刷新过，在线人数已是本轮最新值，不需要额外请求
                SessionRecorder.sample(r);
                String statistics = owner + "\n" + statistics(logUtil, room);
                if (recorder != null && recorder.isRunning() && recorder.getStartTime() != null) {
                    String tooltip = "【" + recorder.getDefinition() + "】" + recorder.getProgressMsg();
                    trayIconUtil.setToolTip(statistics + "\n" + tooltip);
                    log.info(tooltip);
                    // 只有「自己不会分段」的录制器（FFmpegFlvRecorder）才需要按单文件大小停录重开；
                    // FlvStreamRecorder 内部按 tag/关键帧切 15GB 分段，累计大小超阈值时不能停，
                    // 否则第一段刚切完就被这里误停
                    if (recorder.getSegmentLimitBytes() <= 0
                            && recorder.getDownloadSize() > MAX_SINGLE_FILE_BYTES) {
                        recorder.stop(false);
                        log.info("单个录制文件超过{}，自动结束录制并重新开录", MAX_SINGLE_FILE_BYTES / 1024 / 1024 / 1024 + "G");
                    }
                } else {
                    trayIconUtil.setToolTip(statistics);
                }
                // 统一入口：画质变化、录制结束、异常退出都在这里判断，同一时刻只会有一个启动任务
                ensureRecorder(room);
            }
        };
    }

    private LogUtil getRoomLogUtil(R room) {
        LogUtil logUtil = null;
        try {
            logUtil = new LogUtil(room);
        } catch (IOException e) {
            log.warn("统计日志生成异常：{}", ThrowableUtil.getAllCauseMessage(e));
        }
        return logUtil;
    }

    public abstract String statistics(LogUtil logUtil, R room);


    private void completeRecordFile(String path) {
        completeRecordFile(path, -1L, -1L, null);
    }

    /**
     * 录制收尾：校验文件 → 按需转码 → 把最终产物写进场次历史
     *
     * @param path            录制产出的原始文件路径
     * @param durationMs      录制时长，未知传 -1
     * @param definition      录制清晰度档位，未知传 null
     */
    private void completeRecordFile(String path, long totalBytes, long durationMs, String definition) {
        Path srcPath = Paths.get(path);
        if (!Files.exists(srcPath) || Files.isDirectory(srcPath)) {
            log.warn("{}文件不存在，或不是一个文件", path);
            return;
        }
        long size = -1;
        try {
            size = Files.size(srcPath);
            if (size <= 0) {
                log.warn("{}录制文件大小为：{}B,", path, size);
                if (size == 0) {
                    Files.deleteIfExists(srcPath);
                }
                return;
            }
        } catch (IOException e) {
            log.error(ThrowableUtil.getAllCauseMessage(e));
        }
        log.info("录制文件:{},大小:{}", path, FileUtil.fileSizeStr(size));

        // 转码线程里要引用，必须拿到 effectively final 的副本
        final long fileSize = totalBytes > 0 ? totalBytes : size;
        // 录制开始时的场次快照：转码结束时当前场次可能已经收尾，不能再从内存取
        final long sessionId = recordSessionId;

        if (!setting.isConvertFlvToMp4()) {
            registerFile(path, fileSize, durationMs, definition, sessionId, true);
            writeSegmentSubtitle(path, durationMs);
            return;
        }

        final FlvToMp4 converter;
        try {
            // ffmpeg 路径缺失时构造器直接抛 IllegalArgumentException：
            // 必须在提交任务前就拿到实例，不能把 null 留到子线程里再 NPE
            converter = new FlvToMp4(setting.getFfmpegPath());
        } catch (IllegalArgumentException e) {
            log.warn("转码不可用（{}），直接按原文件登记：{}", e.getMessage(), path);
            registerFile(path, fileSize, durationMs, definition, sessionId, true);
            writeSegmentSubtitle(path, durationMs);
            return;
        }

        final String output = path.substring(0, path.lastIndexOf(".")) + ".mp4";
        final String taskName = (room.getNickname() == null ? room.getId() : room.getNickname())
                + "-" + Paths.get(path).getFileName();
        // 先按原文件登记（静默，不提示）：大文件转码要几分钟，期间「下播收尾 + 进程退出」都可能发生，
        // 先把这一段写进历史，转码成功后再把这条改成 mp4，录像绝不会因为转码没跑完就消失
        registerFile(path, fileSize, durationMs, definition, sessionId, false);
        Future<?> future = FlvTranscodeQueue.submit(taskName, () -> {
            boolean convert;
            try {
                convert = converter.convert(path, output);
            } catch (Throwable t) {
                log.error("转码任务异常：{}", ThrowableUtil.getAllCauseMessage(t));
                convert = false;
            }
            if (!convert) {
                // 转码失败：历史里已经有原文件那条，提示一下真实路径即可
                log.warn("FLV转MP4未完成，保留原文件记录：{}", path);
                trayIconUtil.notifyMessage("录制文件保存路径：" + path);
                writeSegmentSubtitle(path, durationMs);
                return;
            }
            try {
                log.debug("FlvToMp4视频转换完成！源文件：{} 放入回收站", path);
                FileTrashUtil.deleteOrMoveToTrash(srcPath);
            } catch (Exception e) {
                // 源文件没清理掉：历史里那条仍指向原文件，内容没丢
                log.error("FlvToMp4视频转换完成后清理源文件失败，保留原文件记录：" + ThrowableUtil.getAllCauseMessage(e));
                trayIconUtil.notifyMessage("录制文件保存路径：" + path);
                writeSegmentSubtitle(path, durationMs);
                return;
            }
            // 把原文件那条改成成品 mp4，同一段录像在历史里只留一条
            long outSize = -1;
            try {
                outSize = Files.size(Paths.get(output));
            } catch (IOException ignore) {
            }
            try {
                SessionRecorder.replaceFile(room, sessionId, path, output, outSize, durationMs, definition);
                trayIconUtil.notifyMessage("录制文件保存路径：" + output);
            } catch (Exception e) {
                log.error("MP4 更新历史失败：{}，{}", output, ThrowableUtil.getAllCauseMessage(e));
            }
            writeSegmentSubtitle(output, durationMs);
        });
        if (future == null) {
            // 队列已满：原文件已经登记过，不排队等待，提示保留原文件即可
            trayIconUtil.notifyMessage("转码队列已满，保留原文件：" + path);
            writeSegmentSubtitle(path, durationMs);
            return;
        }
        transcodeFuture = future;
        trayIconUtil.setToolTip("录制文件: " + path + " 视频转码中...");
    }

    /**
     * 给一个视频切片生成同名字幕（放在视频旁边，如 xxx.mp4 -> xxx.ass）。
     * <p>
     * 一场直播可能切成多个视频，弹幕日志却只有一份；这里按视频自身的开始时间 + 时长
     * 从同一份日志里截出属于它的那一段，字幕时间轴与这个视频对齐。
     * 日志文件可能很大，放到独立线程里做，不阻塞录制收尾。
     */
    private void writeSegmentSubtitle(String mediaPath, long durationMs) {
        Path logPath = recordDanmakuLog;
        if (logPath == null) {
            logPath = currentDanmakuLog();
        }
        if (logPath == null) {
            // 没开弹幕/平台不支持：本来就没有字幕可切
            return;
        }
        final Path logFile = logPath;
        final Path media = Paths.get(mediaPath);
        Thread worker = new Thread(() -> {
            try {
                File ass = VideoSubtitleWriter.write(logFile, media, durationMs);
                if (ass != null) {
                    log.info("分段字幕已生成：{}", ass.getAbsolutePath());
                }
            } catch (Throwable t) {
                log.warn("分段字幕生成失败：{}，{}", media, ThrowableUtil.getAllCauseMessage(t));
            }
        }, "segment-subtitle");
        worker.setDaemon(true);
        worker.start();
    }

    /** 当前房间的弹幕聊天日志路径；取不到返回 null */
    private Path currentDanmakuLog() {
        M monitor = roomMonitor;
        if (monitor == null) {
            return null;
        }
        try {
            return monitor.danmakuLogPath();
        } catch (Throwable t) {
            log.debug("获取弹幕日志路径失败：{}", t.getMessage());
            return null;
        }
    }

    /**
     * 登记录制产物
     *
     * @param notify 是否弹托盘提示：提前登记原文件时静默，等最终产物确定再提示一次
     */    private void registerFile(String path, long fileSize, long durationMs, String definition,
                              long sessionId, boolean notify) {
        try {
            SessionRecorder.recordFile(room, sessionId, path, fileSize, durationMs, definition);
            if (notify) {
                trayIconUtil.notifyMessage("录制文件保存路径：" + path);
            }
        } catch (Exception e) {
            // 转码队列线程里抛异常会被 FutureTask 吞掉，这里必须自己记日志
            log.error("录像登记历史失败：{}，{}", path, ThrowableUtil.getAllCauseMessage(e));
        }
    }

    /** 当前录制清晰度档位，录制器未创建时返回 null */
    private String currentDefinition() {
        Recorder r = this.recorder;
        return r == null ? null : r.getDefinition();
    }

    private RecorderTask getRecorderTask() {        RecorderTask.ActionListener actionListener = new RecorderTask.ActionListener() {
            @Override
            public void recorderStart(String url, String saveFilePath, String definition) {
                // 录制一开始就把场次钉住：这段录像的产物永远归属这一场，
                // 哪怕转码拖到下播之后才结束
                recordSessionId = SessionRecorder.currentSessionId(room);
                // 弹幕日志同样在开录时快照：下播收尾先把弹幕日志关掉并置空，
                // 而录像往往要等转码完成才落定，那时再问就只剩 null
                recordDanmakuLog = currentDanmakuLog();
                trayIconUtil.setStartRecordStatue(true);
            }

            @Override
            public void recorderComplete(String saveFilePath, long totalBytes, long totalDurationMS) {
                completeRecordFile(saveFilePath, totalBytes, totalDurationMS, currentDefinition());
                tryRecord(room);
            }

            @Override
            public void recorderSegment(String saveFilePath, long totalBytes, long totalDurationMS) {
                // 按大小分段：非末尾分段写完就先转码/入库，录制继续，不用等整场结束
                completeRecordFile(saveFilePath, totalBytes, totalDurationMS, currentDefinition());
            }

            @Override
            public void recorderError(Throwable throwable, String saveFilePath) {
                log.error("FLV录制中发生异常：{}", ThrowableUtil.getAllCauseMessage(throwable));
                completeRecordFile(saveFilePath, -1L, -1L, currentDefinition());
                if (throwable instanceof InterruptedException) {
                    // 主动停止录制也会走到这里，不算故障，不参与健康检查计数
                    return;
                }
                markRecordError();
                alertService().send(AlertLevel.WARN, AlertService.MONITOR_CATEGORY, "record-error",
                        "录制中断 · " + (room.getNickname() == null ? room.getId() : room.getNickname()),
                        "录制过程发生异常：" + ThrowableUtil.getAllCauseMessage(throwable) + "\n"
                                + "文件：" + saveFilePath + "\n"
                                + "已按退避策略安排自动重试，若短时间内反复出现会再发一条严重告警。",
                        null, alertScope(room));
                if (isRunning.get()) {
                    long retryDelay = TimeSleepUtil.nextDelay(recordRetryPolicy);
                    if (retryDelay >= 10) {
                        recordRetryPolicy.reset();
                    }
                    log.warn("录制异常，{} 秒后重试", retryDelay);
                    try {
                        TimeSleepUtil.sleepSeconds(retryDelay);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                tryRecord(room);
            }

            @Override
            public void onFailure(Throwable e) {
                synchronized (recordLock) {
                    recordStartPending = false;
                }
                lastRecordFailMs = System.currentTimeMillis();
                markRecordError();
                log.error("FLV录制发生异常：" + ThrowableUtil.getAllCauseMessage(e), e);
                alertService().send(AlertLevel.WARN, AlertService.MONITOR_CATEGORY, "record-start-fail",
                        "录制启动失败 · " + (room.getNickname() == null ? room.getId() : room.getNickname()),
                        "创建/启动录制器失败：" + ThrowableUtil.getAllCauseMessage(e) + "\n"
                                + "会在下一个监听周期自动重试，若持续失败请检查直播流与录制目录。",
                        null, alertScope(room));
            }

            @Override
            public void onRecorderCreated(Recorder re) {
                Recorder previous;
                synchronized (recordLock) {
                    previous = recorder;
                    recorder = re;
                    recordStartPending = false;
                    lastRecordFailMs = 0L;
                }
                // 兜底：理论上旧录制器已在启动前停掉，这里防止极端并发下两路同时写同一个文件
                if (previous != null && previous != re && previous.isRunning()) {
                    log.warn("检测到上一路录制仍未退出，先结束它再使用新录制器");
                    previous.stop(true);
                }
                // 创建过程中用户点了「停止录制」，新录制器不要再启动
                if (!recordFlag.get() && re.isRunning()) {
                    re.stop(false);
                }
            }
        };
        RecorderTask task = new RecorderTask(setting);
        task.setActionListener(actionListener);
        return task;
    }


    /**
     * 确保录制器处于「正在录制目标画质」的状态，所有启动入口统一走这里：
     * 1. 未开播 / 已关录制 / 监听已停 → 直接返回；
     * 2. 已有一路录制在跑且清晰度正是设置的那档 → 什么都不做（避免多个回调重复启动）；
     * 3. 清晰度被改过 → 记录候选，并请求下一轮监听周期改用 refresh(true) 强制刷新校验，
     *    连续 3 个周期一致才切换（用户手动改画质档位时立即切换）；
     * 4. 已有启动任务排队、或刚失败处于退避期 → 本次忽略，避免并发创建多个录制器互相 stop。
     */
    private void ensureRecorder(R room) {
        if (!recordFlag.get() || !room.isLiving() || !isRunning.get()) {
            return;
        }
        synchronized (recordLock) {
            if (!recordFlag.get() || !room.isLiving() || !isRunning.get()) {
                return;
            }
            if (recordStartPending) {
                return;
            }
            if (System.currentTimeMillis() - lastRecordFailMs < 3000L) {
                return;
            }
            if (recorderTask == null) {
                recorderTask = getRecorderTask();
            }
            Map.Entry<String, String> selected = room.getSelectedStream();
            if (selected == null) {
                log.warn("{}[{}]暂未获取到直播流，本轮不启动录制", room.getPlatform().getName(), room.getId());
                return;
            }
            String expected = selected.getKey();
            RecordQuality quality = room.getRecordQuality();
            Recorder current = recorder;
            // 新录制器还没进入 run()（startTime 为空）时不要再创建一个
            if (current != null && !current.isRunning() && current.getStartTime() == null) {
                return;
            }
            if (current != null && current.isRunning() && expected.equals(current.getDefinition())) {
                appliedQuality = quality;
                resetPendingDefinition();
                return;
            }
            // 用户手动改了录制画质档位：立即生效，不等待复验
            boolean qualityChangedByUser = appliedQuality != null && appliedQuality != quality;
            if (current != null && current.isRunning() && !qualityChangedByUser) {
                // 应录画质变了：只记录候选，本轮不切换；
                // 通过 requestForceNextRefresh 把下一轮监听周期的常规刷新升级为 refresh(true)，
                // 不在本轮 onProgress 里追加刷新，避免同一周期刷两次
                if (!expected.equals(pendingDefinition)) {
                    pendingDefinition = expected;
                    pendingDefinitionCount = 0;
                    roomMonitor.requestForceNextRefresh();
                    log.info("录制画质候选变更为【{}】，下一轮起每 {} 秒强制刷新校验一次，需连续 {} 次一致",
                            expected, room.getSetting().getDelayIntervalSec(), QUALITY_SWITCH_CONFIRM_COUNT);
                    return;
                }
                if (!recordFlag.get() || !room.isLiving() || !isRunning.get()) {
                    return;
                }
                // 本轮数据来自上一轮请求的 refresh(true) 强制刷新，直接比对
                Map.Entry<String, String> reSelected = room.getSelectedStream();
                if (reSelected == null) {
                    return;
                }
                String reDefinition = reSelected.getKey();
                if (!reDefinition.equals(pendingDefinition)) {
                    // 强制刷新后候选又变了：重新计数，继续观察
                    log.info("画质切换校验中候选由【{}】变为【{}】，重新计数", pendingDefinition, reDefinition);
                    pendingDefinition = reDefinition;
                    pendingDefinitionCount = 0;
                    roomMonitor.requestForceNextRefresh();
                    return;
                }
                pendingDefinitionCount++;
                if (pendingDefinitionCount < QUALITY_SWITCH_CONFIRM_COUNT) {
                    log.info("录制画质候选【{}】校验 {}/{} 次一致，继续观察",
                            pendingDefinition, pendingDefinitionCount, QUALITY_SWITCH_CONFIRM_COUNT);
                    roomMonitor.requestForceNextRefresh();
                    return;
                }
                log.info("录制画质候选【{}】连续 {} 次校验一致，确认切换",
                        pendingDefinition, QUALITY_SWITCH_CONFIRM_COUNT);
                expected = pendingDefinition;
            }
            if (current != null && current.isRunning()) {
                log.info("录制画质已切换【{} >> {}】，结束当前录制并重新开始", current.getDefinition(), expected);
                current.stop(false);
            }
            resetPendingDefinition();
            appliedQuality = quality;
            recordStartPending = true;
            recorderTask.run(room);
        }
    }

    /** 清空画质切换候选状态 */
    private void resetPendingDefinition() {
        pendingDefinition = null;
        pendingDefinitionCount = 0;
    }

    private void tryRecord(R room) {
        trayIconUtil.setStartRecordStatue(false);
        if (room.isLiving()) {
            try {
                roomMonitor.refresh(true);
            } catch (Exception e) {
                log.error("直播监听刷新异常：{}", ThrowableUtil.getAllCauseMessage(e));
            }
        }
        if (room.isLiving() && isRunning.get() && recordFlag.get()) {
            ensureRecorder(room);
        } else {
            if (recorder != null) {
                recorder.stop(false);
            }
        }
    }


    protected TrayIconUtil.ClickListener getClickListener() {

        return new TrayIconUtil.ClickListener() {
            @Override
            public boolean startRecordClick(ActionEvent e) {
                return startRecord();
            }

            @Override
            public boolean stopRecordClick(ActionEvent e) {
                return stopRecord();
            }

            @Override
            public boolean closeClick(ActionEvent e) {
                setIsForceStop(true);//退出监听循环
                notifyMonitorStop("monitor-stop-manual", "手动停止监听");
                exit();
                return !RunMode.FILE.equals(setting.getRunMode());//判断是否终止程序
            }

            @Override
            public void iconClick(ActionEvent e) {
                if (recorder == null || recorder.getSaveFilePath() == null) {
                    String home = System.getProperty("user.dir");
                    // getBasePathStr 现在返回绝对路径，不能再和 user.dir 拼接
                    Path path = Paths.get(RoomUtils.getBasePathStr(room));
                    if (Files.exists(path)) {
                        openDirectory(path.toString());
                    } else {
                        openDirectory(home);
                    }
                } else {
                    openDirectory(Paths.get(recorder.getSaveFilePath()).getParent().toString());
                }
            }

            @Override
            public String openWebClick(ActionEvent e) {
                return room.getRoomUrl();
            }

            @Override
            public String playVideo(ActionEvent e) {
                if (room.isLiving()) {
                    try {
                        String playUrl = room.getPlayFlvUrl();
                        if (room.getPlatform() == Room.Platform.Bili) {
                            int port = Integer.parseInt(System.getProperty("monitor.port"));
                            String proxy = "http://localhost:" + port + "/proxy?url=" + URLEncoder.encode(playUrl, "UTF-8")
                                    + "&header_Referer=" + URLEncoder.encode("https://live.bilibili.com/", "UTF-8")
                                    + "&header_Origin=" + URLEncoder.encode("https://live.bilibili.com", "UTF-8")
                                    + "&header_User-Agent=" + URLEncoder.encode(Constant.User_Agent, "UTF-8");
                            playUrl = proxy;
                        }
                        return "http://localhost:" + System.getProperty("monitor.port") + "/FLVPlayer.html?shared=" + URLEncoder.encode(playUrl, "UTF-8");
                    } catch (Exception ignored) {
                    }
                } else {
                    try {
                        return "http://localhost:" + System.getProperty("monitor.port") + "/FLVPlayer.html";
                    } catch (Exception ignored) {
                    }
                }
                return null;
            }

            @Override
            public String openMonitor(ActionEvent e) {
                return System.getProperty("monitor.url");
            }

            @Override
            public String openDouYinVideoParse(ActionEvent e) {
                String mUrl = System.getProperty("monitor.url");
                return mUrl.replace("/?", "/DouYinVideoPares.html?");
            }
        };
    }

    public synchronized boolean stopRecord() {
        if (recorder != null && recorder.isRunning()) {
            recordFlag.set(false);
            recorder.stop(false);
            return true;
        }
        return false;
    }

    /**
     * 录制是否处于“已提交、创建中”的启动阶段。
     * 用于界面展示启动中状态，避免这段空窗期被当成未录制而重复点击。
     */
    public boolean isRecordPending() {
        return recordStartPending;
    }

    public synchronized boolean startRecord() {
        if (TrialState.isTrialExpired()) {
            log.warn("试用期已结束，拒绝开启录制：{}", room == null ? "-" : room.getId());
            return false;
        }
        if (recorderTask == null) {
            recorderTask = getRecorderTask();
        }
        if (room.isLiving() && (recorder == null || !recorder.isRunning())) {
            recordFlag.set(true);
            ensureRecorder(room);
            // 只有真正提交了启动任务（或已在启动中）才算成功；
            // 无可用直播流、失败退避期内被忽略时返回 false，避免“提示成功但没录”
            return recordStartPending;
        }
        return false;
    }

    public void exit() {
        unregisterHealthProbe();
        stop();
        if (recorder != null && recorder.isRunning()) {
            recordFlag.set(false);
            recorder.stop(false);
            recorder = null;
        }
        if (recorderTask != null) {
            recorderTask.shutdown();
            recorderTask = null;
        }
        Future<?> pendingTranscode = transcodeFuture;
        transcodeFuture = null;        if (FlvTranscodeQueue.isRunning(pendingTranscode)) {
            // 只等「真在转码」的这一段；排队中的任务不该阻塞停止接口
            // 转码只是收尾动作，不能无限等待：万一 ffmpeg 僵死，停止接口会被长期挂住
            long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(10);
            while (!pendingTranscode.isDone() && System.currentTimeMillis() < deadline) {
                try {
                    TimeUnit.SECONDS.sleep(1);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (!pendingTranscode.isDone()) {
                log.warn("等待FLV转MP4结束超时(10s)，跳过等待，继续停止流程");
            }
        }
    }

    /**
     * 组装开播/下播播报文案（保留 Markdown 结构：标题 + 直播间/播放地址 + 页脚）。
     * 息知、邮件、钉钉、企微都能直接读这份文本。
     */
    public String buildLivingMarkdown(R room) {
        String nickname = room.getNickname() == null ? room.getId() : room.getNickname();
        String platform = room.getPlatform() == null ? "" : room.getPlatform().getName();
        boolean living = room.isLiving();
        StringBuilder md = new StringBuilder();
        md.append("**").append(living ? "🔴 开播通知" : "⚪ 下播通知")
                .append(" · ").append(nickname).append("**\n\n");
        md.append("**平台：** ").append(platform).append("  \n");
        md.append("**直播间：** ").append(nickname);
        if (room.getId() != null && !room.getId().trim().isEmpty()) {
            md.append("（").append(room.getId()).append("）");
        }
        // 两个空格 + 换行是 Markdown 硬换行；单个 \n 是软换行，部分渲染器会把下一行并到同一段
        md.append("  \n");
        if (living) {
            if (room.getTitle() != null && !room.getTitle().trim().isEmpty()) {
                md.append("**标题：** ").append(room.getTitle().trim()).append("\n");
            }
            boolean hasEntry = room.getRoomUrl() != null && !room.getRoomUrl().trim().isEmpty();
            Map.Entry<String, String> entry = null;
            // B站请求头限制，无法在线播放
            if (room.getPlatform() != Room.Platform.Bili) {
                entry = room.getHighestStream();
            }
            if (hasEntry || entry != null) {
                md.append("\n**观看入口**\n");
                if (hasEntry) {
                    md.append("- [进入直播间](").append(room.getRoomUrl().trim()).append(")\n");
                }
                if (entry != null && entry.getValue() != null) {
                    String qn = entry.getKey();
                    String flvUrl = entry.getValue().startsWith("http:")
                            ? entry.getValue().replace("http:", "https:") : entry.getValue();
                    try {
                        String encode = EncryptUtil.enBase64Str(flvUrl);//使用Base64Encoder编码
                        String url = "https://zhangheng0805.github.io/FLVPlayer/?shared=" + encode;
                        md.append("- [").append(qn).append(" 在线观看](").append(url).append(")\n");
                    } catch (Exception ignored) {
                    }
                }
            }
        } else {
            md.append("**状态：** 本场直播已结束\n");
        }
        md.append(buildNoticeFooter());
        return md.toString();
    }

    private String buildNoticeFooter() {
        return "\n\n---\n\n**个人链接：** "
                + "[微信公众号](" + Constant.WeChatOfficialAccount + ") · "
                + "[Bilibili](https://space.bilibili.com/520318232) · "
                + "[直播监控平台](https://zhangheng0805.github.io/LiveMonitoringRecordingPage/) · "
                + "[程序源码](https://github.com/ZhangHeng0805/LiveMonitoringRecording)";
    }

    /**
     * 兼容旧入口：只发息知（NetWorkMain 等处仍可继续用）
     */
    public void xiZhiSendMsg(NotificationUtil notificationUtil, R room) {
        try {
            notificationUtil.xiZhiSendMsg(Constant.Application, buildLivingMarkdown(room));
        } catch (Exception e) {
            log.error("xiZhiSendMsg发生异常：" + ThrowableUtil.getAllCauseMessage(e));
        }
    }

    /**
     * 非直播通知：手动停止监听 / 监听异常退出。
     * 使用「监听通知」分类，渠道可在 notice.&lt;channel&gt;.types 里选择是否接收。
     */
    public void notifyMonitorStop(String code, String reason) {
        R target = room;
        if (target == null || !monitorStopNotified.compareAndSet(false, true)) {
            return;
        }
        try {
            String name = target.getNickname() == null ? target.getId() : target.getNickname();
            String platform = target.getPlatform() == null ? "" : target.getPlatform().getName();
            String title = reason + " · " + name;
            alertService().send(AlertLevel.INFO, AlertService.MONITOR_CATEGORY, code, title,
                    buildMonitorStopMarkdown(target, platform, reason, code), null, alertScope(target));
        } catch (Exception e) {
            log.error("监听停止通知失败：{}", ThrowableUtil.getAllCauseMessage(e));
        }
    }

    private String buildMonitorStopMarkdown(R target, String platform, String reason, String code) {
        String name = target.getNickname() == null ? target.getId() : target.getNickname();
        String icon = "monitor-stop-manual".equals(code) ? "⏹️" : "⚠️";
        StringBuilder md = new StringBuilder();
        md.append("**").append(icon).append(" ").append(reason)
                .append(" · ").append(name).append("**\n\n");
        md.append("**平台：** ").append(platform).append("  \n");
        md.append("**直播间：** ").append(name);
        if (target.getId() != null && !target.getId().trim().isEmpty()) {
            md.append("（").append(target.getId()).append("）");
        }
        md.append("\n\n**说明：** ");
        if ("monitor-stop-manual".equals(code)) {
            md.append("本次为手动停止监听，不代表主播真实下播。\n");
        } else {
            md.append("监听线程未收到真实下播事件就退出了，请检查网络、平台状态或程序日志。\n");
        }
        if (target.getRoomUrl() != null && !target.getRoomUrl().trim().isEmpty()) {
            md.append("\n- [进入直播间](").append(target.getRoomUrl().trim()).append(")\n");
        }
        md.append(buildNoticeFooter());
        return md.toString();
    }

    /**
     * 直播通知统一入口：开播 / 下播都从这里走多渠道，代码里不再单独调息知，
     * 避免同一事件被推两遍。
     */
    protected void notifyLivingEvent(String code, String title, R room) {
        R target = room == null ? this.room : room;
        if (target == null) {
            return;
        }
        try {
            alertService().send(AlertLevel.INFO, AlertService.LIVE_CATEGORY, code, title,
                    buildLivingMarkdown(target), null, alertScope(target));
        } catch (Exception e) {
            log.error("直播通知发送失败：{}", ThrowableUtil.getAllCauseMessage(e));
        }
    }
}
