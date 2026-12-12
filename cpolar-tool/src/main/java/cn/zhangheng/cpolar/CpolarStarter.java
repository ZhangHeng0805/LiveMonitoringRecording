package cn.zhangheng.cpolar;

import cn.hutool.core.map.MapUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import cn.zhangheng.common.cron.CronTask;
import cn.zhangheng.common.policy.count.ExponentialCountPolicy;
import cn.zhangheng.common.setting.ConfigKit;
import cn.zhangheng.common.task.AsyncTaskQueue;
import cn.zhangheng.common.task.TaskCallback;
import cn.zhangheng.cpolar.git.GitUtil;
import com.zhangheng.bean.Debouncer;
import com.zhangheng.file.TxtOperation;
import com.zhangheng.log.AsyncBatchLogger;
import com.zhangheng.util.HttpURLConnectionUtil;
import com.zhangheng.util.ThrowableUtil;
import com.zhangheng.util.TimeUtil;
import com.zhangheng.util.UserAgentUtil;
import lombok.Getter;
import lombok.Setter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.ParseException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 利用cpolar端口映射工具实现内网穿透，
 * 并将映射的外网URL自动更新至git上，
 * 实现实时获取最新的映射外网URL地址
 */
public class CpolarStarter {
    private static final Logger log = LoggerFactory.getLogger(CpolarStarter.class);
    private Process process = null;
    private AsyncBatchLogger logger = null;

    private CpolarSetting cpolarSetting = null;
    private Debouncer debouncer;
    //    private static final String gitRepoDir = "F:\\Git Project\\LiveMonitoringRecordingPage";
    //    private static final String gitFileRelativePath = "redirect/json/config.json";
    //    private static final String exePath = "./bin/cpolar.exe";
    @Setter
    private String cpolarDailyUpdateGitCron;
    @Getter
    private final String[] localCommand = {"http", "8005"};
    @Getter
    private volatile boolean isRunning;
    @Getter
    private volatile boolean isUpdateGitSuccess;
    @Getter
    private volatile String publicUrl;
    @Getter
    private volatile long updateGitTime;
    /** cpolar 进程最后一次退出的退出码，-1 表示还没退出过 */
    @Getter
    private volatile int lastExitCode = -1;
    /** cpolar 进程最后一次退出的时间 */
    @Getter
    private volatile long lastExitTime;
    /** 退出说明，方便告警里带上下文 */
    @Getter
    private volatile String lastExitDetail;
    /**
     * 是否由外部主动调用 {@link #stop(boolean)} 停止。
     * true 表示「我们让它停的」，false 表示它自己退出了——后者才需要告警。
     */
    @Getter
    private volatile boolean stopRequested;
    /** 最近一次 Git 同步失败的时间，0 表示从未失败 */
    @Getter
    private volatile long lastGitFailTime;
    /** 最近一次 Git 同步失败的原因 */
    @Getter
    private volatile String lastGitFailReason;
    // 单独业务线程池执行git操作
    private AsyncTaskQueue gitTask;
    private CronTask cronTask;
    @Getter
    private volatile boolean isGitRunning = false;//git操作是否正在运行（含队列退避等待重试期间）
    /**
     * 当前这一轮 Git 同步已执行的尝试次数。
     * AsyncTaskQueue 每次重试都会重新执行同一个任务体，因此在任务体入口自增即可得到“第 N 次尝试”；
     * 新一轮同步提交前重置为 0。
     */
    @Getter
    private final AtomicInteger gitAttempt = new AtomicInteger(0);

    public CpolarStarter() {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            stop(true);
        }));
    }

    public static void main(String[] args) throws RuntimeException {
        String mapping = args.length > 0 ? args[args.length - 1] : "8005";
        new CpolarStarter().start(Integer.parseInt(mapping));
    }

    private void init() {
        debouncer = new Debouncer(1000);
        gitTask = new AsyncTaskQueue(1, 10, 10, () -> new ExponentialCountPolicy(5, 2, 300), TimeUnit.SECONDS, "CpolarStarter-GitTask");
        gitTask.start();
        logger = new AsyncBatchLogger(Paths.get("./logs/cpolar-run.log"));
        cpolarSetting = ConfigKit.get(CpolarSetting.class, true);
        if (StrUtil.isNotBlank(cpolarDailyUpdateGitCron)) {
            try {
                cronTask = new CronTask("cpolar定时更新Git", cpolarDailyUpdateGitCron, () -> {
                    if (isRunning()) {
                        triggerGitUpload();
                    }
                });
                cronTask.start();
            } catch (ParseException e) {
                log.error("cronTask任务创建失败！{}", ThrowableUtil.getAllCauseMessage(e));
            }
        }
    }

    public void start(int port) throws RuntimeException {
        try {
            init();
            localCommand[1] = String.valueOf(port);
            // 新一轮启动：复位「主动停止」标记，否则上一轮 stop() 留下的 true 会掩盖这次异常退出
            stopRequested = false;
            lastExitCode = -1;
            lastExitTime = 0L;
            lastExitDetail = null;
            System.out.println("=====启动HTTP端口映射 " + port + "=====");
            highLog("运行命令: " + String.join(" ", localCommand), "info");
            if (!Files.exists(Paths.get(cpolarSetting.getExePath()))) {
                highLog(cpolarSetting.getExePath() + "端口映射工具不存在！", "warn");
                return;
            }
            ProcessBuilder pb = new ProcessBuilder(cpolarSetting.getExePath(),
                    localCommand[0],
                    localCommand[1],
                    "--log-level=info",
                    "-log=stdout"
            );
            isRunning = true;
            pb.redirectErrorStream(true);// 合并错误流
            process = pb.start();
            // 单独线程读取字节流，手动处理\r \n
            Thread thread = new Thread(() -> processResult(process));
            thread.setName("CpolarStarterProcessResult");
            thread.setDaemon(true);
            thread.start();
            int i = process.waitFor();
            highLog("程序退出码:" + i, "info");
            lastExitCode = i;
            lastExitTime = System.currentTimeMillis();
            lastExitDetail = "进程退出码 " + i + (stopRequested ? "（主动停止）" : "（非主动退出）");
            publicUrl = null;
        } catch (Exception e) {
            highLog("启动运行异常:" + ThrowableUtil.getAllCauseMessage(e), "error");
            throw new RuntimeException("cpolar工具启动异常", e);
        } finally {
            // 这里是进程自己结束或启动失败，不算外部主动停止，交给上层判断是否需要告警
            stop(false, false);
        }
    }

    public void stop(boolean force) {
        stop(force, true);
    }

    /**
     * @param requested true 表示由外部主动停止（面板、销毁、关停）；false 表示进程自身退出后的收尾
     */
    private void stop(boolean force, boolean requested) {
        if (requested) {
            stopRequested = true;
        }
        isRunning = false;
        if (gitTask != null) {
            gitTask.forceShutdown();
        }
        if (cronTask != null) {
            cronTask.close();
        }
        if (debouncer != null) {
            debouncer.destroy();
        }
        if (logger != null) {
            logger.shutdown();
        }
        if (process != null && process.isAlive()) {
            if (force) {
                process.destroyForcibly();
            } else {
                process.destroy();
            }
            try {
                if (!process.waitFor(5, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                }
            } catch (InterruptedException e) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
            }
        }
    }

    private void processResult(Process process) {
        // 读取输出信息
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            AppLog appLog = new AppLog();
            while ((line = reader.readLine()) != null) {
                try {
                    processResult(line, appLog);
                } catch (Exception e) {
                    highLog("处理processResult异常:" + ThrowableUtil.getAllCauseMessage(e), "error");
                }
            }
        } catch (IOException e) {
            highLog("读取process信息异常:" + ThrowableUtil.getAllCauseMessage(e), "error");
        }
    }

    private void processResult(String line, AppLog appLog) {
        AppLog log = LogParser.parseLogLine(line, appLog);
        if (log != null) {
            String msg = log.getMsg();
            if (msg.contains("Tunnel established at")) {
                highLog(log.toString());
                debouncer.debounce(() -> {
                    publicUrl = msg.substring(msg.lastIndexOf("at ") + 3);
                    try {
                        triggerGitUpload();
                        highLog("获取URl更新: " + publicUrl, "info");
                    } catch (Exception e) {
                        highLog("更新GitURL文件失败:" + ThrowableUtil.getAllCauseMessage(e), "error");
                    }
                });
            }
        }
    }

    private String getIPTicket() {
        HttpURLConnection connection = null;
        try {
            connection = HttpURLConnectionUtil.getRequest("https://ip.cn/", MapUtil.of("User-Agent", UserAgentUtil.getRandomPc()));
            String bodyStr = HttpURLConnectionUtil.responseBodyStr(connection);
            int index;
            if ((index = bodyStr.indexOf("_ticket")) > 0) {
                String tmp1 = bodyStr.substring(index);
                String tmp2 = tmp1.substring(0, tmp1.indexOf(";"));
                return tmp2.substring(tmp2.indexOf("\"") + 1, tmp2.lastIndexOf("\""));
            }
        } catch (Exception e) {
        } finally {
            HttpURLConnectionUtil.close(connection);
        }
        return null;
    }

    private void updateGitURLFile() throws Exception {
        try {
            if (publicUrl == null || !isRunning())
                throw new RuntimeException("cpolar未运行或未获取公网地址，无法更新Git文件");
            JSONObject jsonObject = JSONUtil.createObj().set("redirectUrl", publicUrl)
                    .set("localCommand", String.join(" ", localCommand))
                    .set("ip", JSONUtil.createObj().set("ticket", getIPTicket()))
                    .set("updateTime", TimeUtil.getNowTime());
            Path file = Paths.get(cpolarSetting.getGitRepoDir(), cpolarSetting.getGitFileRelativePath());
            highLog(jsonObject.toString(), "info");
            String json = jsonObject.toStringPretty();
            TxtOperation.writeTxtFile(json, file.toFile(), "UTF-8", false);
            GitUtil.gitUploadFile(cpolarSetting.getGitRepoDir(), cpolarSetting.getGitFileRelativePath(), "自动提交");
            updateGitTime = System.currentTimeMillis();
            isUpdateGitSuccess = true;
        } catch (Exception e) {
            isUpdateGitSuccess = false;
            throw e;
        }
    }

    public void triggerGitUpload() {
        if (isGitRunning) {
            return;
        }
        isGitRunning = true;
        gitAttempt.set(0);
        try {
            gitTask.submit(() -> {
                // 队列重试时会再次进入本任务体，入口自增即当前尝试序号（首次为 1）
                int attempt = gitAttempt.incrementAndGet();
                log.debug("Git 同步第 {} 次尝试开始", attempt);
                updateGitURLFile();
                return null;
            }, new TaskCallback<Object>() {
                @Override
                public void onSuccess(Object result) {
                    log.debug("成功更新提交Git文件！共尝试 {} 次", gitAttempt.get());
                    isGitRunning = false;
                }

                @Override
                public void onFailure(Throwable e) {
                    isGitRunning = false;
                    lastGitFailTime = System.currentTimeMillis();
                    lastGitFailReason = ThrowableUtil.getAllCauseMessage(e);
                    highLog("更新提交Git文件失败（共尝试 " + gitAttempt.get() + " 次）:" + lastGitFailReason, "error");
                }
            });
        } catch (Exception e) {
            // 队列未启动/拒绝提交等异常时复位，避免 isGitRunning 永久为 true 导致后续无法再触发
            isGitRunning = false;
            gitAttempt.set(0);
            lastGitFailTime = System.currentTimeMillis();
            lastGitFailReason = ThrowableUtil.getAllCauseMessage(e);
            highLog("提交Git同步任务失败:" + lastGitFailReason, "error");
            throw new RuntimeException("提交Git同步任务失败", e);
        }
    }


    private void highLog(String msg, String level) {
        msg = TimeUtil.getNowTime() + " [" + level + "] " + msg;
        highLog(msg);
    }

    private void highLog(String msg) {
        logger.highLog(msg);
        System.out.println(msg);
    }
}