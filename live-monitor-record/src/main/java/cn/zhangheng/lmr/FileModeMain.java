package cn.zhangheng.lmr;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.bean.copier.CopyOptions;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONUtil;
import cn.zhangheng.browser.factory.PlaywrightBrowserFactory;
import cn.zhangheng.common.setting.ConfigKit;
import cn.zhangheng.lmr.http_server.LocalMonitorHttpServer;
import cn.zhangheng.lmr.service.CpolarToolStarter;
import cn.zhangheng.lmr.service.LocalHttpServerStarter;
import cn.zhangheng.lmr.service.ServerStarterManager;
import cn.zhangheng.record.activation.ActivationResult;
import cn.zhangheng.record.activation.ActivationUtil;
import cn.zhangheng.record.activation.TrialState;
import cn.zhangheng.record.activation.TrialWatcher;
import cn.zhangheng.record.activation.WarnException;
import cn.zhangheng.record.bean.Constant;
import cn.zhangheng.record.bean.Room;
import cn.zhangheng.record.bean.Setting;
import cn.zhangheng.record.bean.enums.RunMode;
import cn.zhangheng.record.service.MonitorMain;
import cn.zhangheng.record.util.RoomUtils;
import cn.zhangheng.record.util.TrayIconUtil;
import cn.zhangheng.record.video.FlvTranscodeQueue;
import cn.zhangheng.lmr.bean.RoomFileModel;
import cn.zhangheng.lmr.bean.RoomJson;
import com.zhangheng.file.FileUtil;
import com.zhangheng.util.ThrowableUtil;
import com.zhangheng.util.TimeUtil;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.awt.*;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/09/25 星期四 01:15
 * @version: 1.0
 * @description: 通过直播监听文件的形式启动监听，可以同时监听多个
 */
@Slf4j
public class FileModeMain {
    @Getter
    private static String basePath = "./room";
    @Getter
    private static final String fileSuffix = ".room.json";
    @Getter
    private static ThreadPoolExecutor ThreadPool = null;
    @Getter
    private static final ConcurrentHashMap<Path, RoomFileModel> roomFileMap = new ConcurrentHashMap<>();

    /**
     * 新增/恢复监听时的全局锁。
     * <p>
     * 按房间加锁只能防"同一房间重复新增"，防不住"不同房间同时新增"一起挤过监听上限。
     * 这里让「数一遍正在监听的房间 → 写监听文件 → 提交线程」整段串行，上限才是硬的。
     */
    private static final Object MONITOR_SLOT_LOCK = new Object();
    @Getter
    private static final ConcurrentHashMap<Room.Platform, Integer> platformMap = new ConcurrentHashMap<>();
    private static final ServerStarterManager starterManager = new ServerStarterManager();
    private static final AtomicInteger runCount = new AtomicInteger(0);
    private static final Setting setting = ConfigKit.get(Setting.class);

    public static void main(String[] args) throws Exception {
        try {
            //单实例运行：配置 app.singleInstance=false 时允许同时开多个
            if (!ensureSingleInstance()) return;
            if (verifyActivation()) return;
            startTrialWatcher();
            if (args.length > 0) {
                basePath = args[0];
            }
            List<Path> paths = retrieveFile(basePath);
            //添加相关服务
            starterManager.addStarter(new LocalHttpServerStarter());
            CpolarToolStarter cpolarToolStarter = new CpolarToolStarter();
            cpolarToolStarter.setDelayedSec(2);
            starterManager.addStarter(cpolarToolStarter);
            starterManager.startAllServer();//启动服务
            //浏览器每天低峰重启一次，清理 Playwright 累积的上下文和临时文件
            PlaywrightBrowserFactory.startDailyRestartScheduler(
                    setting.isBrowserDailyRestartEnabled(),
                    setting.getBrowserDailyRestartCron(),
                    setting.getBrowserDailyRestartTime());

            int maxMonitorThreads = setting.getMaxMonitorThreads();
            ThreadPool = new ThreadPoolExecutor(
                    1,
                    maxMonitorThreads,
                    30, TimeUnit.SECONDS,
                    new SynchronousQueue<>()// 关键：不存排队任务，没有空闲线程就新建线程直到max
                    );
            log.info("启动监听线程数：{}个", paths.size());
            if (paths.isEmpty()) {
                log.warn("未发现可用的监听文件（目录：{}），程序保持运行，可直接在监听面板中新增直播间",
                        Paths.get(basePath).toAbsolutePath());
            }
            for (int i = 0; i < paths.size(); i++) {
                Path file = paths.get(i);
                try {
                    submitRoomFileModel(file);
                } catch (RuntimeException e) {
                    log.error("启动失败: {}", ThrowableUtil.getAllCauseMessage(e));
                }
                try {
                    //延时启动
                    TimeUnit.SECONDS.sleep(i + 1);
                } catch (InterruptedException ignored) {
                }
            }
            // 没有任何监听在运行时，提供常驻托盘入口并自动打开面板，避免托盘无图标时找不到地址
            openPanelWhenIdle(true);
        } catch (Exception e) {
            log.error(e.getMessage(), e);
        } finally {
            if (ThreadPool != null) {
                ThreadPool.awaitTermination(Long.MAX_VALUE, TimeUnit.SECONDS);
            }
            starterManager.stopAllServer();
        }


    }

    private static FileChannel instanceLockChannel;
    private static FileLock instanceLock;

    /**
     * 单实例运行检查（配置项 app.singleInstance，默认 true）：
     * 同一目录下用 logs/instance.lock 的排他文件锁判定，锁随进程退出自动释放，
     * 因此崩溃残留的 pid / 锁文件不会挡住下次启动。
     *
     * @return true=可以继续启动；false=已有实例在运行
     */
    private static boolean ensureSingleInstance() {
        if (!setting.isSingleInstance()) {
            log.info("单实例运行已关闭（app.singleInstance=false），允许同时运行多个实例");
            return true;
        }
        try {
            File logDir = new File("logs");
            if (!logDir.isDirectory() && !logDir.mkdirs()) {
                log.warn("创建 logs 目录失败，跳过单实例检查");
                return true;
            }
            instanceLockChannel = new RandomAccessFile(new File(logDir, "instance.lock"), "rw").getChannel();
            instanceLock = instanceLockChannel.tryLock();
            if (instanceLock == null) {
                String port = readRunningPort();
                log.warn("检测到程序已在运行（面板端口 {}），本次启动退出", port == null ? "未知" : port);
                notifyAlreadyRunning(port);
                return false;
            }
            //记录 pid，供外层启动器和重复启动检查使用
            writeTextFile(new File(logDir, "jvm.pid"), String.valueOf(currentPid()));
            return true;
        } catch (Exception e) {
            //锁异常不能把程序挡在门外
            log.warn("单实例检查异常，按未运行处理：{}", ThrowableUtil.getAllCauseMessage(e));
            return true;
        }
    }

    /** 读取已运行实例真实监听端口（端口被占用时程序会自动顺延，配置里的端口不一定准） */
    private static String readRunningPort() {
        try {
            File file = new File("logs/server.port");
            if (!file.isFile()) return null;
            String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).trim();
            return text.isEmpty() ? null : text;
        } catch (Exception e) {
            return null;
        }
    }

    private static void writeTextFile(File file, String text) {
        try {
            Files.write(file.toPath(), text.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            log.warn("写入 {} 失败：{}", file, ThrowableUtil.getAllCauseMessage(e));
        }
    }

    private static long currentPid() {
        try {
            return Long.parseLong(ManagementFactory.getRuntimeMXBean().getName().split("@")[0]);
        } catch (Exception e) {
            return -1L;
        }
    }

    /** 重复启动时提示并打开已在运行的面板 */
    private static void notifyAlreadyRunning(String port) {
        String url = port == null ? null : LocalMonitorHttpServer.getMainUrl(Integer.parseInt(port));
        String message = url == null
                ? "程序已经在运行，本次启动已退出。\n请从系统托盘的右键菜单打开监听面板。"
                : "程序已经在运行，本次启动已退出。\n已为你打开监听面板：" + url;
        try {
            SwingUtilities.invokeAndWait(() -> JOptionPane.showMessageDialog(null, message,
                    Constant.Application, JOptionPane.INFORMATION_MESSAGE));
            if (url != null && Desktop.isDesktopSupported()) {
                Desktop.getDesktop().browse(new URI(url));
            }
        } catch (Exception e) {
            log.warn("重复启动提示显示失败：{}", ThrowableUtil.getAllCauseMessage(e));
        }
    }

    private static boolean verifyActivation() throws InterruptedException {
        ActivationResult activation = ActivationUtil.checkActivation(Constant.deviceUniqueId,
                setting.getActivateVoucherPath(), setting.getTrialDays());
        if (activation.isBlocked()) {
            TrayIconUtil iconUtil = TrayIconUtil.getInstance(Constant.Application);
            iconUtil.notifyMessage(activation.getMessage(), TrayIcon.MessageType.ERROR);
            log.error("启动失败！{}", activation.getMessage());
            TimeUnit.SECONDS.sleep(3);
            iconUtil.shutdown();
            return true;
        }
        if (activation.hasMessage()) {
            TrayIconUtil iconUtil = TrayIconUtil.getInstance(Constant.Application);
            log.warn(activation.getMessage());
            iconUtil.notifyMessage(activation.getMessage(), TrayIcon.MessageType.WARNING);
            TimeUnit.SECONDS.sleep(3);
            iconUtil.shutdown();
        }
        return false;
    }

    /**
     * 试用期运行期提醒：注入托盘气泡实现并启动自检线程（已激活时内部会直接跳过）
     */
    private static void startTrialWatcher() {
        TrialWatcher.setNotifier((message, error) -> {
            final TrayIconUtil icon = TrayIconUtil.getInstance("trial-notice", Constant.Application);
            if (icon == null) {
                log.warn("无可用托盘图标，试用提醒仅记录日志：{}", message);
                return;
            }
            icon.notifyMessage(message, error ? TrayIcon.MessageType.ERROR : TrayIcon.MessageType.WARNING);
            // 通知图标只用于提醒，几秒后移除，避免长期占用托盘位
            Thread closer = new Thread(() -> {
                try {
                    TimeUnit.SECONDS.sleep(5);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                icon.shutdown();
            }, "trial-notice-close");
            closer.setDaemon(true);
            closer.start();
        });
        TrialWatcher.start(Constant.deviceUniqueId, setting.getActivateVoucherPath(), setting.getTrialDays());
    }

    /**
     * 空闲入口托盘：没有任何监听在运行时，常驻一个图标并提供“监控界面”入口，
     * 同时自动打开监听面板，避免用户找不到面板地址。
     */
    private static final String IDLE_TRAY_KEY = "file-mode-idle";
    /** 同一时刻只允许一个空闲探测线程，避免并发创建托盘实例 */
    private static final java.util.concurrent.atomic.AtomicBoolean idleProbing =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private static void openPanelWhenIdle(boolean autoOpenBrowser) {
        if (!idleProbing.compareAndSet(false, true)) return;
        Thread t = new Thread(() -> {
            try {
                // 等本地 HTTP 服务把 monitor.url 写好，也让启动中的房间先完成注册
                TimeUnit.SECONDS.sleep(3);
                String url = System.getProperty("monitor.url");
                if (runCount.get() > 0) {
                    // 已有监听在运行，各房间自带托盘入口，不需要兜底
                    closeIdleTray();
                    return;
                }
                TrayIconUtil util = null;
                try {
                    util = TrayIconUtil.getInstance(IDLE_TRAY_KEY, Constant.Application + "(面板入口)");
                    if (util == null || util.getTrayIcon() == null) {
                        log.warn("系统托盘不可用，监听面板地址：{}", url);
                    } else if (runCount.get() > 0) {
                        // 创建图标期间房间刚好启动成功，立刻回收，避免多占一个托盘位
                        util.shutdown();
                    } else {
                        util.setToolTip("直播监听面板：" + url);
                        util.setPoPTitle("直播监听面板", "右键 → 监控界面");
                        util.setMenuVisible(util.getOpenRoomMenu(), false);
                        util.setMenuVisible(util.getPlayFlvVideo(), false);
                        util.setMenuVisible(util.getDouyinVideoParseVideoMenu(), false);
                        if (util.getCloseMenu() != null) util.getCloseMenu().setText("退出程序");
                        util.setClickListener(new TrayIconUtil.ClickListener() {
                            @Override
                            public String openMonitor(java.awt.event.ActionEvent e) {
                                return System.getProperty("monitor.url");
                            }

                            @Override
                            public boolean closeClick(java.awt.event.ActionEvent e) {
                                // 返回 false 阻止默认的 System.exit(0)，走统一收尾流程
                                FileModeMain.shutdown("托盘退出程序");
                                return false;
                            }

                            @Override
                            public void iconClick(java.awt.event.ActionEvent e) {
                                String panelUrl = System.getProperty("monitor.url");
                                if (StrUtil.isNotBlank(panelUrl)) TrayIconUtil.openWebpage(panelUrl);
                            }
                        });
                    }
                } catch (Throwable e) {
                    log.warn("创建空闲面板入口托盘失败：{}", ThrowableUtil.getAllCauseMessage(e));
                }
                if (StrUtil.isNotBlank(url)) {
                    if (autoOpenBrowser) {
                        log.info("当前没有运行中的监听，正在打开监听面板：{}", url);
                        TrayIconUtil.openWebpage(url);
                    } else {
                        log.info("当前没有运行中的监听，可通过托盘「监控界面」或地址访问：{}", url);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                idleProbing.set(false);
            }
        }, "idle-panel");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 回收空闲入口托盘（有房间启动成功或已有监听在跑时调用）
     */
    private static void closeIdleTray() {
        TrayIconUtil util = TrayIconUtil.getPresent(IDLE_TRAY_KEY);
        if (util == null) return;
        try {
            util.shutdown();
            log.debug("已回收空闲面板入口托盘");
        } catch (Throwable e) {
            log.warn("回收空闲面板入口托盘失败：{}", ThrowableUtil.getAllCauseMessage(e));
        }
    }


    private static List<Path> retrieveFile(String basePath) {
        Path dir = Paths.get(basePath);
        try {
            if (!Files.exists(dir)) {
                // 首次启动或目录被删时自动建目录，避免因“没有监听文件”直接启动失败
                Files.createDirectories(dir);
                log.warn("监听文件目录不存在，已自动创建：{}", dir.toAbsolutePath());
                return new ArrayList<>();
            }
            try (Stream<Path> list = Files.list(dir)) {
                return list.filter(Files::isRegularFile)
                        .filter(f -> f.getFileName().toString().endsWith(FileModeMain.fileSuffix))
                        .collect(Collectors.toList());
            }
        } catch (IOException e) {
            // 目录权限异常等也不阻断启动：按“没有监听文件”处理，面板里可以新增
            log.warn("遍历监听文件目录失败，本次按无监听文件启动：{}", ThrowableUtil.getAllCauseMessage(e));
            return new ArrayList<>();
        }
    }

    public static void startMonitor(Path file) {
        String key;
        RoomFileModel model = null;
        boolean startFailed = true;
        try {
            //解析文件
            String s = String.join("", Files.readAllLines(file));
            RoomJson bean = JSONUtil.toBean(s, RoomJson.class);
            boolean isEnable = bean.isEnable();
            if (!isEnable) return;//判断使用启用
            boolean autoRecord = bean.isAutoRecord();
            String id = bean.getId();
            if (StrUtil.isBlank(id)) throw new IllegalArgumentException(file + "中直播ID不能为空!");
            Room.Platform platform = bean.getPlatform();
            if (platform == null) throw new IllegalArgumentException(file + "中直播平台不能为空!");
            Setting set = bean.convert(BeanUtil.copyProperties(setting, Setting.class));
            if (!RunMode.FILE.equals(set.getRunMode())) {
                set.setRunMode(RunMode.FILE);
            }
            //直播间标识
            key = platform.name() + "-" + id;
            Thread.currentThread().setName(key);
            model = new RoomFileModel();
            model.setId(key);
            model.setFilePath(file);
            roomFileMap.put(file, model);
            // 有房间接入后回收空闲面板入口，避免多占一个托盘位
            closeIdleTray();
            Main main = new Main();
            model.setMain(main);
            runCount.incrementAndGet();
            platformMap.compute(platform, (k, v) -> v == null ? 1 : v + 1);
            log.debug("{} 监听文件开始运行!", file);
            model.setStartTime();
            main.start(set, id, platform, autoRecord);
            startFailed = false;
            log.debug("{} 监听文件结束运行!", file);
        } catch (Throwable e) {
            log.error("{} 监听发生异常:{}", file, e.getMessage(), e);
        } finally {
            endMonitor(model);
            // 启动阶段失败（解析失败/平台为空/授权异常等）只记录告警，保留注册的监听记录
            // 否则房间会从列表里消失，用户既看不到也无法手动重启
            if (startFailed) {
                log.warn("{} 监听启动失败，已保留监听记录，可在页面手动重启", file);
            }
        }
    }

    private static void endMonitor(RoomFileModel model) {
        if (model == null) return;
        // 幂等：接口主动停止时会先收尾一次，监听线程真正退出后的 finally 还会再调一次，这里保证只执行一次
        synchronized (model) {
            if (model.isEnded()) {
                return;
            }
            model.setEnded(true);
        }
        runCount.decrementAndGet();
        model.setEndTime();
        Room room = model.getMain() == null ? null : model.getMain().getRoom();
        if (room == null || room.getPlatform() == null) {
            // 还没进入监听就退出了，没有运行记录可清理
            log.warn("{} 监听未成功进入到直播间，跳过收尾", model.getId());
            return;
        }
        Room.Platform platform = room.getPlatform();
        platformMap.compute(platform, (k, v) -> v == null ? 0 : v - 1);
        if (platformMap.get(Room.Platform.DouYin) == null || platformMap.get(Room.Platform.DouYin) < 1) {
            PlaywrightBrowserFactory.destroy();
        }
        log.info("{}个监听运行情况：{}", runCount.get(), platformMap);

        if (StrUtil.isNotBlank(room.getNickname())) {
            File file = model.getFilePath().toFile();
            String json = FileUtil.readString(file, StandardCharsets.UTF_8);
            RoomJson bean = JSONUtil.toBean(json, RoomJson.class);
            String basePathStr = RoomUtils.getBasePathStr(room);
            String savePath = bean.getSavePath();
            // 统一转绝对路径再比较：旧配置存的是相对路径，直接比较字符串会误判成“改名”，
            // 升级后会白白移动一次目录
            Path newPath = Paths.get(basePathStr).toAbsolutePath().normalize();
            Path oldPath = StrUtil.isBlank(savePath) ? null : Paths.get(savePath).toAbsolutePath().normalize();
            if (oldPath != null && !newPath.equals(oldPath) && Files.exists(oldPath)) {
                if (String.valueOf(oldPath.getRoot()).equals(String.valueOf(newPath.getRoot()))) {
                    try {
                        Files.move(oldPath, newPath);
                    } catch (IOException e) {
                        log.error("文件夹重命名失败!");
                    }
                } else {
                    // 录制目录换到别的盘时不搬历史文件，避免开机时大文件跨盘复制
                    log.warn("录制目录已变更到其它磁盘，保留原目录不迁移：{} -> {}", oldPath, newPath);
                }
            }
            bean.setName(room.getNickname());
            bean.setSavePath(newPath.toString());
            FileUtil.writeString(JSONUtil.toJsonPrettyStr(bean), file, StandardCharsets.UTF_8);//修改重写
        }
        if (runCount.get() < 1) {
            log.info("所有直播监听已结束，程序保持待命（网页接口仍在运行，可通过页面「退出程序」结束进程）");
            // 全部监听结束、托盘可能已随房间图标一起消失，补回一个面板入口（不主动弹浏览器）
            openPanelWhenIdle(false);
        }
    }

    /**
     * 通过接口停止监听：先发停止信号，再同步做一次收尾。
     * 监听线程若卡在无超时的网络 IO 里暂时退不出去，也不会让页面一直停留在“运行中”，
     * 收尾完成后该房间可以立即重新启动监听（endMonitor 幂等，线程后续退出不会重复收尾）。
     */
    public static void stopMonitor(RoomFileModel model) {
        if (model == null) return;
        Main main = model.getMain();
        MonitorMain<?, ?> monitorMain = main == null ? null : main.getMonitorMain();
        if (monitorMain != null) {
            monitorMain.setIsForceStop(true);
            monitorMain.notifyMonitorStop("monitor-stop-manual", "手动停止监听");
            monitorMain.exit();
        }
        endMonitor(model);
    }

    /**
     * 优雅退出程序（供 HTTP 接口 action/exit 在秘钥校验通过后调用）
     * 顺序：通知所有监听停止 → 关闭浏览器 → 关闭监听线程池 → 停止 HTTP/cpolar 服务 → 退出进程
     *
     * @param reason 退出来源，仅用于日志
     */
    public static void shutdown(String reason) {
        log.info("收到退出指令({})，开始终止程序...", reason);
        Thread hook = new Thread(() -> {
            try {
                // 先给 HTTP 响应留出返回时间
                TimeUnit.MILLISECONDS.sleep(500);
                for (RoomFileModel model : roomFileMap.values()) {
                    if (model == null || model.getMain() == null) continue;
                    MonitorMain<?, ?> monitorMain = model.getMain().getMonitorMain();
                    if (monitorMain == null) continue;
                    try {
                        monitorMain.setIsForceStop(true);
                        monitorMain.exit();
                    } catch (Throwable t) {
                        log.warn("停止监听{}失败:{}", model.getId(), t.getMessage());
                    }
                }
                // 等等录制任务把文件写完、监听线程退出
                TimeUnit.SECONDS.sleep(2);
                // 转码是守护线程，退出前给一个有限宽限，尽量把已排队的录像转完
                if (!FlvTranscodeQueue.awaitIdle(TimeUnit.SECONDS.toMillis(10))) {
                    log.warn("退出时仍有转码任务未完成，未转码的录像会保留原始 flv 文件");
                }
                try {
                    PlaywrightBrowserFactory.closeBrowser();
                } catch (Throwable t) {
                    log.warn("关闭浏览器失败:{}", t.getMessage());
                }
                ThreadPoolExecutor pool = ThreadPool;
                if (pool != null) {
                    pool.shutdownNow();
                    try {
                        pool.awaitTermination(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }
                starterManager.stopAllServer();
            } catch (Throwable t) {
                log.error("退出清理异常:{}", ThrowableUtil.getAllCauseMessage(t));
            } finally {
                log.info("程序已退出");
                System.exit(0);
            }
        }, "shutdown-hook");
        hook.setDaemon(false);
        hook.start();
    }

    private static void submitRoomFileModel(Path path) {
        try {
            if (path == null) {
                log.warn("监听文件path为null，无法重新启动监听");
                return;
            }
            ThreadPool.execute(() -> {
                startMonitor(path);
            });
        } catch (RejectedExecutionException e) {
            // 处理任务被拒绝的情况（如线程池关闭、队列满等）
            String s = path + " 监听任务提交失败，线程池可能已关闭或任务队列已满: " + e.getMessage();
            log.warn(s);
            throw new RuntimeException(s, e);
        } catch (Exception e) {
            String s = path + " 提交监听任务发生异常: " + e.getMessage();
            log.error("提交任务发生异常: {}", s);
            throw new RuntimeException(s, e);
        }
    }

    public static void restartMain(String key) throws RuntimeException {
        if (TrialState.isTrialExpired()) {
            throw new RuntimeException("试用期已结束，请获取激活码后再启动监听！");
        }
        RoomFileModel model = getModelById(key);
        if (model == null) throw new RuntimeException(key + "直播标识不存在");
        if (model.isRunning()) throw new RuntimeException("直播监听已启动运行,不可重复启动");
        // 从停止态重新启动同样占一个监听名额，满了就别让它排队
        String blocked = monitorLimitMessage("启动");
        if (blocked != null) throw new RuntimeException(blocked);
        submitRoomFileModel(model.getFilePath());
    }


    public static void delMain(String key) throws WarnException, IOException {
        RoomFileModel model = getModelById(key);
        if (model == null) throw new WarnException(key + "直播监听不存在！");
        if (model.isRunning()) throw new WarnException(key + "直播监听已开启！请先停止后删除");
        Path filePath = model.getFilePath();
        String read = FileUtil.readString(filePath.toFile(), StandardCharsets.UTF_8);
        RoomJson bean = JSONUtil.toBean(read, RoomJson.class);
        bean.setEnable(false);
        File file = FileUtil.writeString(JSONUtil.toJsonPrettyStr(bean), filePath.toFile(), StandardCharsets.UTF_8);//修改重写
        String baseName = bean.getName() + "-" + bean.getPlatform().name() + "-" + bean.getId();
        String suffix = fileSuffix + ".del";
        Path target = filePath.resolveSibling(baseName + suffix);
        if (Files.exists(target)) {
            // 回收站已有同名文件时追加时间戳，避免把上一次回收的监听文件覆盖掉
            target = filePath.resolveSibling(baseName + "-" + System.currentTimeMillis() + suffix);
        }
        Path rename = FileUtil.rename(file.toPath(), target.getFileName().toString(), false);
        roomFileMap.remove(filePath);
        log.info("{}直播监听已删除,监听文件重命名:{}", key, rename.toString());
    }

    /**
     * 保存面板里提交的房间设置：只覆盖提交上来的字段，其它字段保持文件里的原值。
     * 不写文件的话，重启程序后设置会回到旧值（录制画质等房间级配置都依赖它）。
     */
    public static void updateRoomSetting(String key, RoomJson submit) throws Exception {
        RoomFileModel model = getModelById(key);
        if (model == null) throw new WarnException(key + "直播标识不存在");
        Path filePath = model.getFilePath();
        RoomJson bean = JSONUtil.toBean(FileUtil.readString(filePath.toFile(), StandardCharsets.UTF_8), RoomJson.class);
        RoomJson.Setting submitSetting = submit.getSetting();
        if (submitSetting != null) {
            if (bean.getSetting() == null) bean.setSetting(new RoomJson.Setting());
            BeanUtil.copyProperties(submitSetting, bean.getSetting(),
                    CopyOptions.create().setIgnoreNullValue(true).setIgnoreError(true));
        }
        bean.setAutoRecord(submit.isAutoRecord());
        bean.check();
        FileUtil.writeString(JSONUtil.toJsonPrettyStr(bean), filePath.toFile(), StandardCharsets.UTF_8);
        log.info("{}房间设置已保存到 {}", key, filePath.getFileName());
    }

    public static void addMain(RoomJson object) throws WarnException {
        if (TrialState.isTrialExpired()) {
            throw new WarnException("试用期已结束，请获取激活码后再新增监听！");
        }
        if (StrUtil.isBlank(object.getId())) throw new WarnException("直播间ID不能为空!");
        if (object.getPlatform() == null) throw new WarnException("直播平台不能为空!");
        // 房间ID会拼进文件名，禁止路径分隔符和 .. ，防止越界写文件
        if (object.getId().contains("/") || object.getId().contains("\\")
                || object.getId().contains("..") || object.getId().matches("^[A-Za-z]:.*"))
            throw new WarnException("直播间ID包含非法字符!");
        String key = object.getPlatform().name() + "-" + object.getId();
        object.setEnable(true);
        object.check();
        synchronized (MONITOR_SLOT_LOCK) {
            // 重复与上限都在锁内判断：并发新增不同房间时，只有一个能拿到最后一个名额
            RoomFileModel model = getModelById(key);
            if (model != null) throw new WarnException(key + "直播监听已存在！");
            String blocked = monitorLimitMessage("新增");
            if (blocked != null) throw new WarnException(blocked);
            Path path = Paths.get(getBasePath(), key + fileSuffix);
            FileUtil.mkdir(getBasePath());//若目录不存在直接新建
            File file = FileUtil.writeString(JSONUtil.toJsonPrettyStr(object), path.toFile(), StandardCharsets.UTF_8);
            log.info("新增直播监听文件{}创建成功", file.getPath());
            submitRoomFileModel(file.toPath());
        }
    }


    public static void recoverRoomFile(String fileName, RoomJson roomJson) throws Exception {
        String suffix = fileSuffix + ".del";
        if (fileName == null || !fileName.endsWith(suffix))
            throw new WarnException("恢复的监听文件名后缀不符合标准!");
        // 只允许回收站目录下的普通文件名，防止 ../ 造成越界读写
        if (fileName.contains("/") || fileName.contains("\\") || fileName.contains(".."))
            throw new WarnException("恢复的监听文件名不合法!");
        Path delPath = Paths.get(getBasePath(), fileName);
        if (!Files.exists(delPath))
            throw new WarnException("回收站文件不存在:" + fileName);

        String read = FileUtil.readString(delPath.toFile(), StandardCharsets.UTF_8);
        RoomJson bean = JSONUtil.toBean(read, RoomJson.class);
        if (bean.getPlatform() == null || StrUtil.isBlank(bean.getId()))
            throw new WarnException("回收站文件内容不完整，无法恢复!");

        // 提交体允许为空（只点恢复、不改配置时），此时全部沿用文件里的原配置
        RoomJson submit = roomJson == null ? new RoomJson() : roomJson;
        RoomJson.Setting submitSetting = submit.getSetting() == null ? new RoomJson.Setting() : submit.getSetting();
        if (bean.getSetting() == null) bean.setSetting(new RoomJson.Setting());
        BeanUtil.copyProperties(submitSetting, bean.getSetting(), CopyOptions.create().setIgnoreNullValue(true).setIgnoreError(true));

        // 房间级字段：名称、保存路径、自动录制也要写回，否则前端改了不生效
        if (StrUtil.isNotBlank(submit.getName())) bean.setName(submit.getName().trim());
        if (StrUtil.isNotBlank(submit.getSavePath())) bean.setSavePath(submit.getSavePath().trim());
        if (roomJson != null) bean.setAutoRecord(submit.isAutoRecord());
        // 启用状态由程序控制：能恢复出来就是启用
        bean.setEnable(true);
        bean.check();

        // 先判重再动文件，避免重复恢复时文件被改名后留下一个没人管的正式文件
        if (getModelById(bean.getPlatform().name() + "-" + bean.getId()) != null)
            throw new RuntimeException("恢复的直播监听已在运行中!");
        // 恢复等同于新增一路监听，同样受监听上限约束（否则可以从回收站绕开 /addRoom 的限制）
        String blocked = monitorLimitMessage("恢复");
        if (blocked != null) throw new WarnException(blocked);

        String baseName = StrUtil.isBlank(bean.getName())
                ? fileName.substring(0, fileName.length() - suffix.length())
                : bean.getName().trim();
        Path target = delPath.resolveSibling(baseName + "-" + bean.getPlatform().name() + "-" + bean.getId() + fileSuffix);
        if (Files.exists(target))
            throw new WarnException("目标监听文件已存在，请先处理:" + target.getFileName());

        FileUtil.writeString(JSONUtil.toJsonPrettyStr(bean), delPath.toFile(), StandardCharsets.UTF_8);
        // 不覆盖模式改名，防止同名文件被静默覆盖
        Path rename = FileUtil.rename(delPath, target.getFileName().toString(), false);
        submitRoomFileModel(rename);
        log.info("恢复直播监听文件{}成功!", rename);
    }

    public static RoomFileModel getModelById(String id) {
        return roomFileMap.values().stream().filter(m -> m.getId().equals(id)).findFirst().orElse(null);
    }

    /**
     * 当前正在监听（线程占用中）的房间数。
     * <p>
     * 不直接用线程池的 {@code activeCount}：它把"提交监听文件"这类短任务也算进去，
     * 新增的瞬间会多算一个，拿它当上限口径会把最后一个名额自己吃掉。
     */
    public static int runningCount() {
        int running = 0;
        for (RoomFileModel model : roomFileMap.values()) {
            if (model.isRunning()) {
                running++;
            }
        }
        return running;
    }

    /**
     * 监听上限校验：每个正在监听的房间常驻一个线程，线程池容量就是能同时监听的路数。
     * <p>
     * 满了还继续新增，任务只会排在队列里，面板上表现为"新增成功但一直没数据"，
     * 所以提前拦下来，把上限和当前占用一起告诉调用方。
     *
     * @param actionDesc 动作描述（新增 / 恢复 / 启动），拼进提示语
     * @return 拦截原因；还有余量时返回 {@code null}
     */
    private static String monitorLimitMessage(String actionDesc) {
        int limit = ConfigKit.get(Setting.class).getMaxMonitorThreads();
        if (limit <= 0) {
            return null;
        }
        int running = runningCount();
        if (running < limit) {
            return null;
        }
        return StrUtil.format("已达监听上限 {} 个（当前正在监听 {} 个），请先停止部分监听再{}！",
                limit, running, actionDesc);
    }

    public static Map<String, Object> getCounter() {
        List<Map<String, Object>> platformList = new ArrayList<>();
        Map<String, Object> platformData = new HashMap<>();
        long total = 0L;
        for (RoomFileModel model : roomFileMap.values()) {
            Map<String, Object> counter = new HashMap<>();
            Room room = model.getMain().getMonitorMain().getRoom();
            counter.put("id", model.getId());
            counter.put("name", room.getNickname());
            counter.put("url", room.getRoomUrl());
            counter.put("platform", room.getPlatform().getName());
            counter.put("living", room.isLiving());
            counter.put("running", model.isRunning());
            counter.put("intervalSec", room.getSetting().getDelayIntervalSec());
            int count = model.getMain().getMonitorMain().getRoomMonitor().getRefreshCount();
            total += count;
            counter.put("count", count);
            counter.put("updateTime", TimeUtil.toTime(room.getUpdateTime()));
            counter.put("startTime", TimeUtil.toTime(model.getStartTime()));
            counter.put("endTime", model.getEndTime() > 0 ? TimeUtil.toTime(model.getEndTime()) : null);
            platformList.add(counter);
        }

        platformData.put("list", platformList);
        platformData.put("listSize", platformList.size());
        platformData.put("totalCount", total);
        return platformData;
    }
}
