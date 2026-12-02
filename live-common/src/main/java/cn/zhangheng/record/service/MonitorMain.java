package cn.zhangheng.record.service;

import cn.hutool.json.JSONUtil;
import cn.zhangheng.common.policy.count.AppendCountPolicy;
import cn.zhangheng.common.policy.count.CountPolicy;
import cn.zhangheng.common.policy.count.ExponentialCountPolicy;
import cn.zhangheng.common.policy.count.FixedCountPolicy;
import cn.zhangheng.common.util.FileTrashUtil;
import cn.zhangheng.common.util.TimeSleepUtil;
import cn.zhangheng.record.activation.TrialState;
import cn.zhangheng.record.bean.Constant;
import cn.zhangheng.record.bean.Room;
import cn.zhangheng.record.bean.Setting;
import cn.zhangheng.record.bean.enums.MonitorStatus;
import cn.zhangheng.record.bean.enums.RecordQuality;
import cn.zhangheng.record.bean.enums.RunMode;
import cn.zhangheng.record.record.Recorder;
import cn.zhangheng.record.record.RecorderTask;
import cn.zhangheng.record.util.LogUtil;
import cn.zhangheng.record.util.NotificationUtil;
import cn.zhangheng.record.util.RoomUtils;
import cn.zhangheng.record.util.TrayIconUtil;
import cn.zhangheng.record.video.FlvToMp4;
import com.zhangheng.file.FileUtil;
import com.zhangheng.util.EncryptUtil;
import com.zhangheng.util.ThrowableUtil;
import lombok.Getter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.event.ActionEvent;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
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
    protected FlvToMp4 flvToMp4;
    private final CountPolicy monitorRetryPolicy = new AppendCountPolicy(1, 1, 10);
    private final AppendCountPolicy recordRetryPolicy = new AppendCountPolicy(1, 1, 10);
    private final FixedCountPolicy recorderWaitPolicy = new FixedCountPolicy(500);
    private final AtomicBoolean isForceStop = new AtomicBoolean(false);//是否强制停止

    public boolean getIsRunning() {
        return isRunning.get();
    }

    public void setIsForceStop(boolean is) {
        isForceStop.set(is);
    }

    public boolean getIsForceStop() {
        return isForceStop.get();
    }

    public MonitorMain(Setting setting) {
        this.trayIconUtil = TrayIconUtil.getThreadInstance().get();
        trayIconUtil.setStartRecordStatue(null);
        this.setting = setting;
    }

    public void stop() {
        if (isRunning.compareAndSet(true,false)) {
            roomMonitor.stop(true);
        }
        // 停止指令一旦发出就收敛状态：worker 即使卡在无超时的网络 IO 里，页面也不会永远显示"运行中"
        status = MonitorStatus.END;
    }

    protected abstract M getRoomMonitor(R room);

    public void start(R room, boolean isRecord) {
        try {
            this.room = room;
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
            RoomMonitor.RoomListener<R> listener = getRoomListener(room);
            trayIconUtil.setClickListener(getClickListener());
            roomMonitor.setListener(listener);
            roomMonitor.registerMBean();
            do {
                long cycleStart = System.currentTimeMillis();
                try {
                    status = MonitorStatus.RUNNING;
                    roomMonitor.run(false);
                } catch (Exception e) {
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
                // 监听轮次秒退时留 1 秒间隔，避免空转刷日志、反复建 worker
                long spentMs = System.currentTimeMillis() - cycleStart;
                if (getIsRunning() && spentMs < 1000) {
                    log.debug("监听轮次结束过快({}ms)，1 秒后重新进入监听", spentMs);
                    try {
                        TimeUnit.SECONDS.sleep(1);
                    } catch (InterruptedException ignored) {
                    }
                }
            } while (getIsRunning());
        } finally {
            isRunning.set(false);
            status = MonitorStatus.END;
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
    // 本次 start() 内已打印过几次“开始监听”，用于抑制重复刷屏
    private int startLogCount = 0;

    private M.RoomListener<R> getRoomListener(R room) {
        NotificationUtil notificationUtil = new NotificationUtil(setting);
        String owner = room.getPlatform().getName() + "直播间: " + room.getNickname() + " [" + room.getId() + "]";
        trayIconUtil.setPoPTitle(room.getPlatform().getName(), room.getNickname());
        isFliestStart = true;
        startLogCount = 0;
        return new M.RoomListener<R>() {
            @Override
            public void onStart() {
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
                statistics(logUtil, room);
                roomMonitor.stopSubtitle();//关闭弹幕
                isRunning.set(false);
                String msg = "直播监听结束！" + owner;
                log.info(msg);
                if (!getIsForceStop()) {
                    trayIconUtil.notifyMessage(msg);
                    xiZhiSendMsg(notificationUtil, room);
                    notificationUtil.weChatSendMsg(msg);
                    notificationUtil.livingEndHandle();
                }
                exit();
            }

            @Override
            public void onChange(M.State state, R room) {
                log.info("\n{}", JSONUtil.toJsonPrettyStr(room));
                if (state == M.State.NOT_LIVING) {
                    //未开播
                    String msg = owner + "\n未开播，直播间监听中...";
                    trayIconUtil.notifyMessage(msg);
                    trayIconUtil.setToolTip(msg);
                    trayIconUtil.setStartLivingImage(false);
                    log.info(msg);
                } else {
                    // 已开播：先切状态徽章，再处理弹幕/录制
                    trayIconUtil.setStartLivingImage(true);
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
                        xiZhiSendMsg(notificationUtil, room);
                        notificationUtil.weChatSendMsg(msg);
                        notificationUtil.livingStartHandle();
                        isFliestStart = false;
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
                String statistics = owner + "\n" + statistics(logUtil, room);
                if (recorder != null && recorder.isRunning() && recorder.getStartTime() != null) {
                    String tooltip = "【" + recorder.getDefinition() + "】" + recorder.getProgressMsg();
                    trayIconUtil.setToolTip(statistics + "\n" + tooltip);
                    log.info(tooltip);
                    if (recorder.getDownloadSize() > 15L * 1024 * 1024 * 1024) {
                        recorder.stop(false);
                        log.info("录制文件大小超过15G，自动结束录制");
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

        if (setting.isConvertFlvToMp4()) {
            try {
                flvToMp4 = new FlvToMp4(setting.getFfmpegPath());
            } catch (IllegalArgumentException e) {
                log.warn(e.getMessage());
            }
            trayIconUtil.setToolTip("录制文件: " + path + " 视频转码中...");
            Thread thread = new Thread(() -> {
                String output = path.substring(0, path.lastIndexOf(".")) + ".mp4";
                boolean convert = flvToMp4.convert(path, output);
                if (convert) {
                    Thread.currentThread().setName(room.getNickname() + "-FlvToMp4-" + room.getPlatform().name());
                    try {
                        log.debug("FlvToMp4视频转换完成！源文件：{} 放入回收站", path);
                        FileTrashUtil.deleteOrMoveToTrash(srcPath);
                        trayIconUtil.notifyMessage("录制文件保存路径：" + output);
                    } catch (IOException e) {
                        log.error("FlvToMp4视频转换完成后删除源文件失败！" + ThrowableUtil.getAllCauseMessage(e));
                    }
                }
            });
            thread.start();
        } else {
            trayIconUtil.notifyMessage("录制文件保存路径：" + path);
        }
    }

    private RecorderTask getRecorderTask() {
        RecorderTask.ActionListener actionListener = new RecorderTask.ActionListener() {
            @Override
            public void recorderStart(String url, String saveFilePath, String definition) {
                trayIconUtil.setStartRecordStatue(true);
            }

            @Override
            public void recorderComplete(String saveFilePath, long totalBytes, long totalDurationMS) {
                completeRecordFile(saveFilePath);
                tryRecord(room);
            }

            @Override
            public void recorderError(Throwable throwable, String saveFilePath) {
                log.error("FLV录制中发生异常：{}", ThrowableUtil.getAllCauseMessage(throwable));
                completeRecordFile(saveFilePath);
                if (throwable instanceof InterruptedException) {
                    return;
                }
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
                log.error("FLV录制发生异常：" + ThrowableUtil.getAllCauseMessage(e), e);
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
                exit();
                return !RunMode.FILE.equals(room.getSetting().getRunMode());//判断是否终止程序
            }

            @Override
            public void iconClick(ActionEvent e) {
                if (recorder == null || recorder.getSaveFilePath() == null) {
                    String home = System.getProperty("user.dir");
                    Path path = Paths.get(home, RoomUtils.getBasePathStr(room));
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
        if (flvToMp4 != null) {
            // 转码只是收尾动作，不能无限等待：万一 ffmpeg 僵死，停止接口会被长期挂住
            long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(10);
            while (flvToMp4.isRunning() && System.currentTimeMillis() < deadline) {
                try {
                    TimeUnit.SECONDS.sleep(1);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (flvToMp4.isRunning()) {
                log.warn("等待FLV转MP4结束超时(10s)，跳过等待，继续停止流程");
            }
            flvToMp4 = null;
        }
    }

    public void xiZhiSendMsg(NotificationUtil notificationUtil, R room) {
        String title = "**" + room.getNickname() + ", " + room.getPlatform().getName() + (room.isLiving() ? "开播了！ " + room.getTitle() : "下播了！") + "**\t\n";
        String content = "";
        if (room.isLiving()) {
            content += "- 直播间地址: [点击进入直播间](" + room.getRoomUrl() + ")";
            //B站请求头限制，无法在线播放
            if (room.getPlatform() != Room.Platform.Bili) {
                Map.Entry<String, String> entry = room.getHighestStream();
                if (entry != null) {
                    String qn = entry.getKey();
                    String flvUrl = entry.getValue().startsWith("http:") ? entry.getValue().replace("http:", "https:") : entry.getValue();
                    try {
//                String encode = URLEncoder.encode(flvUrl, "UTF-8");//使用URLEncoder编码
                        String encode = EncryptUtil.enBase64Str(flvUrl);//使用Base64Encoder编码
                        String url = "https://zhangheng0805.github.io/FLVPlayer/?shared=" + encode;
                        content += "\t\n- 播放地址: [" + qn + " 纯享版 点击在线观看 可截图和录制直播](" + url + ")";
                    } catch (Exception ignored) {
                    }
                }
            }
        } else {
//            content += "\t\n- " + statistics(null, room);
        }
//            content += "\t\n ![直播封面](data:image/jpeg;base64," + Base64Encoder.encode(HttpUtil.downloadBytes(room.getCover())) + ")";
        String footer = "\t\n------\t\n"
                + "\t\n **个人链接:**\t " +
                "[微信公众号](" + Constant.WeChatOfficialAccount + ")" +
                " / [Bilibili](https://space.bilibili.com/520318232)"
                + " / [直播监控平台](https://zhangheng0805.github.io/LiveMonitoringRecordingPage/)"
                + " / [程序源码](https://github.com/ZhangHeng0805/LiveMonitoringRecording)";

        String msg = title + content + footer;

        try {
            notificationUtil.xiZhiSendMsg(Constant.Application, msg);
        } catch (Exception e) {
            log.error("xiZhiSendMsg发生异常：" + ThrowableUtil.getAllCauseMessage(e));
        }

    }
}
