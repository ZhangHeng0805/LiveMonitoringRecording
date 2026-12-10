package cn.zhangheng.lmr.http_server;

import cn.zhangheng.record.http_server.annotation.OperationLogs;
import cn.zhangheng.record.http_server.handle.MyHandler;
import cn.zhangheng.record.http_server.handle.ProxyHandler;
import cn.zhangheng.record.http_server.handle.StreamFileHandler;
import cn.zhangheng.record.http_server.handle.TextFileHandler;
import cn.zhangheng.lmr.http_server.handler.*;
import cn.zhangheng.lmr.util.AccessLogStore;
import com.sun.net.httpserver.HttpServer;
import com.zhangheng.util.NetworkUtil;
import com.zhangheng.util.ThrowableUtil;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.io.UnsupportedEncodingException;
import java.net.InetSocketAddress;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.concurrent.*;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/09/26 星期五 11:23
 * @version: 1.0
 * @description: 直播监听API
 */
@Slf4j
public class LocalMonitorHttpServer {
    private HttpServer server;
    private final int maxThreadSize = 128;
    private final Semaphore globalSemaphore = new Semaphore((int) (maxThreadSize - (maxThreadSize * 0.2)));
    private ThreadPoolExecutor poolExecutor;
    /** 操作日志与访问日志分开存放：logs/operation_log/operations.log，按天归档 */
    private final AccessLogStore operationLogStore = new AccessLogStore(
            Paths.get("logs/operation_log/operations.log"));
    @Getter
    private int port;

    public LocalMonitorHttpServer(int port) {
        this.port = port;
    }

    public void start() {
        // 注解记录的操作日志落到独立文件，不混进访问日志；写失败只告警，不影响接口
        OperationLogs.setSink(line -> {
            try {
                operationLogStore.append(line);
                // 写操作频率低，逐条刷盘，确保审计记录不会因进程崩溃滞留在缓冲区
                operationLogStore.flush();
            } catch (Exception e) {
                log.warn("写操作日志失败：{}", ThrowableUtil.getAllCauseMessage(e));
            }
        });
        Thread thread = new Thread(() -> {
            while (NetworkUtil.isPortUsed(port)) {
                port++;
            }
            System.setProperty("monitor.port", String.valueOf(getPort()));
            System.setProperty("monitor.url", getMainUrl(port));
            try {
                server = HttpServer.create(new InetSocketAddress("::", port), (int) (maxThreadSize * 1.5));
                poolExecutor = new ThreadPoolExecutor(
                        1, maxThreadSize,
                        30L, TimeUnit.SECONDS, // 空闲线程30秒再销毁
                        new SynchronousQueue<>(),
                        new ThreadFactory() {
                            private int cnt = 0;

                            @Override
                            public Thread newThread(Runnable r) {
                                Thread t = new Thread(r, "http-handler-" + cnt++);
                                t.setDaemon(false);
                                return t;
                            }
                        },
                        new ThreadPoolExecutor.CallerRunsPolicy()
                );
                server.setExecutor(poolExecutor);
                MyHandler.setGlobalSemaphore(globalSemaphore);//统一设置限流信号量
                server.createContext("/", new TextFileHandler("index.html", "text/html"));
                server.createContext("/DouYinVideoPares.html", new TextFileHandler("DouYinVideoPares.html", "text/html"));
                server.createContext("/client-info-report.html", new TextFileHandler("client-info-report.html", "text/html"));
                server.createContext("/operation-log.html", new TextFileHandler("operation-log.html", "text/html"));
                server.createContext("/device-monitor.html", new TextFileHandler("device-monitor.html", "text/html"));
                server.createContext("/history.html", new TextFileHandler("history.html", "text/html"));
                server.createContext("/FLVPlayer.html", new TextFileHandler("FLVPlayer.html", "text/html"));
                server.createContext("/img", new StreamFileHandler("/img/"));
                server.createContext("/js", new StreamFileHandler("/js/", "text/javascript"));
                server.createContext("/css", new StreamFileHandler("/css/", "text/css"));
                server.createContext("/fonts", new StreamFileHandler("/fonts/", "application/octet-stream"));
                server.createContext("/api", new ApiHandler("/api/"));
                server.createContext("/action", new ActionHandler("/action/"));
                server.createContext("/proxy", new ProxyHandler());
                server.createContext("/fileRes", new FileResourcesHandler("/fileRes/"));
                server.createContext("/client-info", new ClientHandler("/client-info/"));
                server.createContext("/operation-log", new OperationLogHandler("/operation-log/", operationLogStore));
                server.createContext("/room-recycle", new RoomRecycleHandler("/room-recycle/"));
                server.createContext("/info", new InfoHandler("/info/"));
                server.createContext("/device", new DeviceMonitorHandler("/device/"));
                server.createContext("/history", new HistoryHandler("/history/"));
                server.createContext("/alert", new AlertHandler("/alert/"));
                server.createContext("/config", new ConfigHandler("/config/"));

            } catch (Exception e) {
                log.error("本地API服务创建失败！{}", ThrowableUtil.getAllCauseMessage(e));
            }
            if (server != null) {
                server.start();
                writePortFile();
                log.info("本地API服务已启动！访问地址: {}", getMainUrl(port));
            }
        });
        thread.setDaemon(true);
        thread.setName("LocalHttpServerApi-" + port);
        thread.start();
    }

    public static String getMainUrl(int port) {
        String url = "http://localhost:" + port + "/";
//        String apiUrl = url + "api/";
        try {
            return url + "?root=" + URLEncoder.encode(url, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return url + "?root=" + url;
        }
    }

    public void stop() {
        if (server != null) {
            server.stop(0);
            log.info("本地API服务已启动已停止！");
        }
    }

    /**
     * 记录实际监听端口到 logs/server.port：
     * 端口被占用时会自动往后顺延，启动器/重复启动提示靠这个文件拿到真实地址
     */
    private void writePortFile() {
        try {
            File dir = new File("logs");
            if (!dir.isDirectory()) dir.mkdirs();
            Files.write(new File(dir, "server.port").toPath(),
                    String.valueOf(port).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            log.warn("记录监听端口失败：{}", ThrowableUtil.getAllCauseMessage(e));
        }
    }
}
