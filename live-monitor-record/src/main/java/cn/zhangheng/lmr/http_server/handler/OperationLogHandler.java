package cn.zhangheng.lmr.http_server.handler;

import cn.zhangheng.lmr.http_server.util.AuthResolvers;
import cn.zhangheng.lmr.util.AccessLogStore;
import cn.zhangheng.record.http_server.router.AnnotationHandler;
import cn.zhangheng.record.http_server.router.AuthPolicy;
import cn.zhangheng.record.http_server.router.Endpoint;
import cn.zhangheng.record.http_server.router.RequestContext;
import com.sun.net.httpserver.Headers;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * 操作日志只读接口：给 operation-log.html 提供原始 JSONL 与文件信息。
 * <p>
 * 操作日志和访问日志分属不同文件，这里复用 {@link AccessLogStore} 的尾部读取能力，
 * 不在接口层做统计，避免把日志原文转成 JSON 再转义一遍。
 *
 * @author: ZhangHeng
 */
public class OperationLogHandler extends AnnotationHandler {

    private static final int DEFAULT_LOG_TAIL_LINES = 1000;

    private final AccessLogStore store;

    public OperationLogHandler(String prefix, AccessLogStore store) {
        super(prefix, AuthResolvers.defaults());
        this.store = store;
    }

    /**
     * 读取操作日志原文。X-Log-* 响应头携带文件路径、行数、大小和修改时间。
     *
     * @param ctx ctx.query().get("maxLines") 只取末尾 N 行；省略时默认 1000 行，传 0 表示全量
     */
    @Endpoint(value = "/log", auth = AuthPolicy.PRIVATE)
    public void logContent(RequestContext ctx) throws IOException {
        if (!store.hasAnyFile()) {
            ctx.exchange().sendResponseHeaders(404, -1);
            return;
        }
        int maxLines = DEFAULT_LOG_TAIL_LINES;
        String raw = ctx.query().get("maxLines");
        if (raw != null && !raw.isEmpty()) {
            try {
                maxLines = Math.max(0, Integer.parseInt(raw.trim()));
            } catch (NumberFormatException ignored) {
            }
        }

        AccessLogStore.Tail tail = store.tail(maxLines);
        if (tail == null) {
            ctx.exchange().sendResponseHeaders(404, -1);
            return;
        }
        Map<String, Object> summary = store.summary();
        List<String> lines = tail.getLines();
        // 保留末尾换行，避免前端按行分割时吞掉最后一条
        String text = String.join("\n", lines) + "\n";
        byte[] body = text.getBytes(StandardCharsets.UTF_8);

        Headers headers = ctx.exchange().getResponseHeaders();
        headers.set("Content-Type", "text/plain; charset=utf-8");
        headers.set("Cache-Control", "no-store");
        headers.set("X-Log-File", store.getLogFileLabel());
        headers.set("X-Log-Lines", String.valueOf(tail.getLoaded()));
        headers.set("X-Log-Total-Lines", String.valueOf(number(summary.get("totalLines"))));
        headers.set("X-Log-Size", String.valueOf(body.length));
        headers.set("X-Log-Modified", String.valueOf(tail.getModified()));
        ctx.exchange().sendResponseHeaders(200, body.length);
        ctx.exchange().getResponseBody().write(body);
    }

    private static long number(Object value) {
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        if (value == null) {
            return 0;
        }
        try {
            return Long.parseLong(value.toString());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
