package cn.zhangheng.lmr.service;

import cn.hutool.core.util.StrUtil;
import cn.zhangheng.common.jmx.JmxAttribute;
import cn.zhangheng.common.jmx.JmxOperation;
import cn.zhangheng.common.jmx.JmxRegisterUtil;
import cn.zhangheng.common.setting.ConfigKit;
import cn.zhangheng.cpolar.CpolarSetting;
import cn.zhangheng.cpolar.CpolarStarter;
import cn.zhangheng.record.alert.AlertLevel;
import cn.zhangheng.record.alert.AlertService;
import cn.zhangheng.record.bean.Setting;
import com.zhangheng.util.ThrowableUtil;
import com.zhangheng.util.TimeUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.management.ObjectName;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/09/16 星期三 22:43
 * @version: 1.0
 * @description:
 */
public class CpolarToolStarter extends Starter {
    private final Logger log = LoggerFactory.getLogger(getClass());
    private Thread thread;
    // ========== MBean 注册 ==========
    private ObjectName mbeanObjectName;
    private final CpolarStarter cpolarStarter;
    /** 面板「组件栏」用：HTTP 线程拿不到启动器实例，这里留一个静态引用 */
    private static volatile CpolarToolStarter INSTANCE;
    /** 巡检周期：cpolar 自行退出、Git 同步失败都要在分钟级被发现，不能等人去翻日志 */
    private static final long GUARD_INTERVAL_MS = 20_000L;
    private volatile Thread guardThread;
    private volatile AlertService alertService;
    /** 已经告警过的退出时间/Git 失败时间，避免同一事件反复推 */
    private long alertedExitTime;
    private long alertedGitFailTime;

    public CpolarToolStarter() {
        INSTANCE = this;
        registerMBean();
        cpolarStarter = new CpolarStarter();
        cpolarStarter.setCpolarDailyUpdateGitCron(ConfigKit.get(Setting.class).getCpolarUpdateGitCron());
    }

    public static CpolarToolStarter getInstance() {
        return INSTANCE;
    }

    /**
     * 组件栏用的只读快照：不抛异常、不含敏感信息（只给路径，不给秘钥之类）
     *
     * @param isDesensitize true 时把本地路径类信息打码（未通过操作秘钥验证的请求）
     */
    public static Map<String, Object> statusSnapshot(boolean isDesensitize) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        boolean configured = Files.exists(Paths.get("cpolar.setting"));
        snapshot.put("configured", configured);
        snapshot.put("exeExists", false);
        CpolarToolStarter instance = INSTANCE;
        if (instance == null) {
            snapshot.put("running", false);
            snapshot.put("publicUrl", null);
            snapshot.put("localCommand", null);
            snapshot.put("startTime", null);
            snapshot.put("updateGitTime", null);
            snapshot.put("updateGitSuccess", false);
            snapshot.put("updateGitRunning", false);
            snapshot.put("updateGitAttempt", 0);
            return snapshot;
        }
        snapshot.put("running", instance.getIsRunning());
        snapshot.put("publicUrl", instance.getPublicUrl());
        snapshot.put("localCommand", instance.getLocalCommand());
        snapshot.put("startTime", instance.updateTime > 0 ? TimeUtil.toTime(instance.updateTime) : null);
        snapshot.put("updateGitTime", instance.getUpdateGitTime());
        snapshot.put("updateGitSuccess", instance.getIsUpdateGit());
        snapshot.put("updateGitRunning", instance.getIsGitRunning());
        snapshot.put("updateGitAttempt", instance.getGitAttempt());
        try {
            CpolarSetting setting = ConfigKit.get(CpolarSetting.class);
            if (setting != null) {
                String exePath = setting.getExePath();
                snapshot.put("exePath", isDesensitize ? "***" : exePath);
                snapshot.put("exeExists", exePath != null && Files.exists(Paths.get(exePath)));
                snapshot.put("gitRepoDir", isDesensitize ? "***" : setting.getGitRepoDir());
                snapshot.put("gitFileRelativePath", isDesensitize ? "***" : setting.getGitFileRelativePath());
            }
        } catch (Exception e) {
            // 未配置/配置损坏时只少这几个字段，不影响面板展示
            instance.log.debug("读取 cpolar.setting 失败：{}", ThrowableUtil.getAllCauseMessage(e));
        }
        return snapshot;
    }

    @Override
    @JmxOperation(desc = "启动服务")
    public void start() {
        // 发行版默认不带内网穿透：缺少 cpolar.setting 时直接跳过，避免日志里出现误导性的“启动失败”
        if (!Files.exists(Paths.get("cpolar.setting"))) {
            log.info("未配置内网穿透（缺少 cpolar.setting），跳过 cpolar 启动");
            return;
        }
        if (thread != null && isRunning()) throw new RuntimeException("cpolar已运行！");
        thread = new Thread(() -> {
            try {
                if (delayedSec > 0) {
                    try {
                        TimeUnit.SECONDS.sleep(delayedSec);
                    } catch (InterruptedException ignored) {
                    }
                }
                int port = System.getProperty("monitor.port") != null ? Integer.parseInt(System.getProperty("monitor.port")) : ConfigKit.get(Setting.class).getMonitorServerPort();
                thread.setName("CpolarToolStarter-" + port);
                setRunning(true);
                cpolarStarter.start(port);
            } catch (Exception e) {
                log.error("cpolar端口映射服务创建失败！{}", ThrowableUtil.getAllCauseMessage(e));
            } finally {
                setRunning(false);
            }
        });
        thread.setDaemon(true);
        thread.start();
        startGuard();
    }

    /**
     * 内网穿透守护：
     * <ol>
     *     <li>cpolar 在「本应运行」期间自己退出（非外部主动 stop）→ 系统告警，外部访问此时已经断掉；</li>
     *     <li>公网地址写入前端仓库的 Git 同步最终失败（队列重试耗尽）→ 系统告警，
     *         此时 cpolar 还在跑，但跳转页会一直指向旧地址。</li>
     * </ol>
     * 只在配置了 cpolar.setting 启动时才有意义，所以由 {@link #start()} 拉起。
     */
    private void startGuard() {
        if (guardThread != null && guardThread.isAlive()) {
            return;
        }
        Thread t = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    TimeUnit.MILLISECONDS.sleep(GUARD_INTERVAL_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                try {
                    checkCpolarExit();
                    checkGitFailure();
                } catch (Exception e) {
                    log.debug("内网穿透巡检异常：{}", ThrowableUtil.getAllCauseMessage(e));
                }
            }
        }, "cpolar-guard");
        t.setDaemon(true);
        guardThread = t;
        t.start();
    }

    /** cpolar 进程自行退出：主动停止不算，启动失败/中途崩溃都要报 */
    private void checkCpolarExit() {
        long exitTime = cpolarStarter.getLastExitTime();
        if (exitTime <= 0 || exitTime <= alertedExitTime) {
            return;
        }
        if (cpolarStarter.isStopRequested()) {
            // 是我们调 stop() 停的：正常关服/重启，不打扰
            alertedExitTime = exitTime;
            return;
        }
        alertedExitTime = exitTime;
        try {
            String content = "内网穿透进程在运行期间自行退出，外部访问已中断。\n"
                    + "退出码：" + cpolarStarter.getLastExitCode() + "\n"
                    + "退出时间：" + TimeUtil.toTime(exitTime) + "\n"
                    + "退出说明：" + StrUtil.blankToDefault(cpolarStarter.getLastExitDetail(), "-") + "\n"
                    + "最后公网地址：" + StrUtil.blankToDefault(cpolarStarter.getPublicUrl(), "未获取到") + "\n"
                    + "最近一次 Git 同步：" + gitSummary() + "\n"
                    + "建议：查看程序目录下 logs/cpolar-run.log，确认 cpolar.setting 的 exePath 是否仍可用、"
                    + "隧道额度是否用尽，必要时在面板重新启动内网穿透。";
            alert().send(AlertLevel.ERROR, AlertService.SYSTEM_CATEGORY, "cpolar-stopped",
                    "内网穿透已自动停止", content, "cpolar");
        } catch (Exception e) {
            log.warn("内网穿透停止告警发送失败：{}", ThrowableUtil.getAllCauseMessage(e));
        }
    }

    /** Git 同步最终失败（循环重试已结束）：公网地址没写进前端仓库 */
    private void checkGitFailure() {
        long failTime = cpolarStarter.getLastGitFailTime();
        if (failTime <= 0 || failTime <= alertedGitFailTime) {
            return;
        }
        alertedGitFailTime = failTime;
        try {
            String content = "公网地址写入前端仓库失败，跳转页会继续指向旧地址。\n"
                    + "失败时间：" + TimeUtil.toTime(failTime) + "\n"
                    + "本次尝试次数：" + cpolarStarter.getGitAttempt().get() + "\n"
                    + "失败原因：" + StrUtil.blankToDefault(cpolarStarter.getLastGitFailReason(), "-") + "\n"
                    + "当前公网地址：" + StrUtil.blankToDefault(cpolarStarter.getPublicUrl(), "未获取到") + "\n"
                    + "cpolar 状态：" + (cpolarStarter.isRunning() ? "运行中" : "已停止") + "\n"
                    + "建议：检查 cpolar.setting 的 gitRepoDir 是否为有效 Git 仓库、"
                    + "本机 git 凭据与网络是否可用（大概率是 push 失败或 index.lock 冲突）。";
            alert().send(AlertLevel.ERROR, AlertService.SYSTEM_CATEGORY, "cpolar-git-fail",
                    "内网穿透 Git 更新失败", content, "cpolar-git");
        } catch (Exception e) {
            log.warn("Git 同步失败告警发送失败：{}", ThrowableUtil.getAllCauseMessage(e));
        }
    }

    private String gitSummary() {
        long failTime = cpolarStarter.getLastGitFailTime();
        if (failTime <= 0) {
            return "无失败记录";
        }
        return "失败（" + TimeUtil.toTime(failTime) + "）："
                + StrUtil.blankToDefault(cpolarStarter.getLastGitFailReason(), "-");
    }

    /** 系统级告警出口（全局 Setting，不绑房间） */
    private AlertService alert() {
        if (alertService == null) {
            synchronized (this) {
                if (alertService == null) {
                    alertService = new AlertService(ConfigKit.get(Setting.class));
                }
            }
        }
        return alertService;
    }

    @Override
    @JmxOperation(desc = "停止服务")
    public void stop() {
        if (thread == null && !isRunning()) {
            // 未启动过（例如没有 cpolar.setting），停止时应静默跳过
            log.debug("cpolar未运行，跳过停止");
            return;
        }
        try {
            cpolarStarter.stop(false);
            thread.interrupt();
            thread = null;
        } catch (Exception e) {
            log.error("cpolar端口映射服务停止失败！{}", ThrowableUtil.getAllCauseMessage(e));
        } finally {
            updateTime = System.currentTimeMillis();
        }
    }

    @Override
    public void destroy() {
        stop();
        if (guardThread != null) {
            guardThread.interrupt();
            guardThread = null;
        }
        unregisterMBean();
    }

    // JMX MBean 注册
    private void registerMBean() {
        String type = "CpolarToolStarter";
        try {
            mbeanObjectName = JmxRegisterUtil.register(this, type);
        } catch (Exception e) {
            log.error("JMX MBean注册失败[{}]", type, e);
        }
    }

    // JMX注销（销毁时调用）
    private void unregisterMBean() {
        try {
            JmxRegisterUtil.unregister(mbeanObjectName);
        } catch (Exception e) {
            log.error("JMX注销异常[{}]", mbeanObjectName.getCanonicalName(), e);
        }
        // 置空，防止重复注销
        mbeanObjectName = null;
    }

    @JmxOperation(desc = "更新Git文件")
    public void updateGitURLFile() {
        try {
            cpolarStarter.triggerGitUpload();
        } catch (Exception e) {
            throw new RuntimeException(ThrowableUtil.getAllCauseMessage(e));
        }
    }

    @JmxAttribute(name = "isRunning", desc = "是否运行")
    public boolean getIsRunning() {
        return isRunning();
    }

    @JmxAttribute(name = "isUpdateGitSuccess", desc = "是否更新Git文件成功")
    public boolean getIsUpdateGit() {
        return cpolarStarter.isUpdateGitSuccess();
    }

    @JmxAttribute(name = "isGitRunning", desc = "Git同步是否进行中（含重试等待）")
    public boolean getIsGitRunning() {
        return cpolarStarter.isGitRunning();
    }

    @JmxAttribute(name = "gitAttempt", desc = "Git同步当前尝试次数")
    public int getGitAttempt() {
        return cpolarStarter.getGitAttempt().get();
    }

    @JmxAttribute(name = "startTime", desc = "启动/停止时间")
    public String getStartTime() {
        String time = TimeUtil.toTime(updateTime);
        return isRunning() ? "启动时间: " + time : "停止时间: " + time;
    }

    @JmxAttribute(name = "updateGitTime", desc = "更新Git文件时间")
    public String getUpdateGitTime() {
        if (cpolarStarter.getUpdateGitTime() > 0) {
            return TimeUtil.toTime(cpolarStarter.getUpdateGitTime());
        } else {
            return null;
        }
    }

    @JmxAttribute(name = "publicUrl", desc = "映射公网地址")
    public String getPublicUrl() {
        return cpolarStarter.getPublicUrl();
    }

    @JmxAttribute(name = "localCommand", desc = "运行命令")
    public String getLocalCommand() {
        return String.join(" ", cpolarStarter.getLocalCommand());
    }

    @JmxAttribute(name = "setting", desc = "设置")
    public CpolarSetting getSetting() {
        return ConfigKit.get(CpolarSetting.class);
    }
}
