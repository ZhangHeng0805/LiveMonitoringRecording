package cn.zhangheng.record.http_server.annotation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.Consumer;

/**
 * 操作日志输出出口。
 *
 * <p>live-common 不直接依赖具体存储实现；宿主程序启动时通过
 * {@link #setSink(Consumer)} 注入文件写入器。未注入时退化为普通 logger，
 * 保证注解本身不会因为宿主没初始化而丢日志或影响接口。</p>
 *
 * @author: ZhangHeng
 */
public final class OperationLogs {

    private static final Logger fallback = LoggerFactory.getLogger("OPERATION_LOG");

    private static volatile Consumer<String> sink;

    private OperationLogs() {
    }

    /**
     * 注入操作日志写入器；传入 null 可恢复为 logger 输出。
     */
    public static void setSink(Consumer<String> writer) {
        sink = writer;
    }

    /**
     * 写一行 JSONL。写入失败不能影响业务接口。
     */
    public static void write(String line) {
        if (line == null || line.trim().isEmpty()) {
            return;
        }
        Consumer<String> current = sink;
        try {
            if (current != null) {
                current.accept(line);
                return;
            }
        } catch (Throwable ignored) {
            // 文件写入异常时继续走 fallback，避免操作日志问题中断业务
        }
        try {
            fallback.info(line);
        } catch (Throwable ignored) {
        }
    }
}
