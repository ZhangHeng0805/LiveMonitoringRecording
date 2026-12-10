package cn.zhangheng.record.http_server.router;

import com.sun.net.httpserver.HttpExchange;
import com.zhangheng.bean.Message;

import java.io.IOException;
import java.util.Map;

import static cn.zhangheng.record.http_server.util.HandlerUtils.parseQuery;
import static cn.zhangheng.record.http_server.util.HandlerUtils.parseRequestBodyStr;

/**
 * 注解式接口方法的入参封装：请求对象 + 统一响应体 + 懒解析的 query/body。
 *
 * @author: ZhangHeng
 */
public class RequestContext {

    /**
     * 处理器是否判定本次响应需要脱敏，由 AnnotationHandler 统一写响应头。
     * <p>
     * 注意：不能挂在 {@code HttpExchange.attribute} 上——JDK8 的 attribute 表在同一个
     * HttpContext 内共享，会把一个请求的判定串到另一个请求上。
     */
    private Boolean desensitize;

    private final HttpExchange exchange;
    private final String prefix;
    private final String indexPath;
    private final String routePath;
    private final Message<Object> message = new Message<>();

    private Map<String, String> query;
    private String body;
    private boolean operationLogSkipped;

    public RequestContext(HttpExchange exchange, String prefix, String indexPath, String routePath) {
        this.exchange = exchange;
        this.prefix = prefix;
        this.indexPath = indexPath;
        this.routePath = routePath;
    }

    public HttpExchange exchange() {
        return exchange;
    }

    /**
     * 当前请求去掉 handler 前缀后的路径
     */
    public String indexPath() {
        return indexPath;
    }

    /**
     * 命中的 {@link Endpoint} 路径
     */
    public String routePath() {
        return routePath;
    }

    /**
     * 统一响应体，方法里只管往里写，框架负责序列化输出
     */
    public Message<Object> message() {
        return message;
    }

    /**
     * 解析后的 URL 查询参数（多个同名参数取第一个）
     */
    public Map<String, String> query() {
        if (query == null) {
            query = parseQuery(exchange);
        }
        return query;
    }

    /**
     * 请求体字符串（只读一次，重复调用返回缓存）
     */
    public String body() throws IOException {
        if (body == null) {
            body = parseRequestBodyStr(exchange, java.nio.charset.StandardCharsets.UTF_8);
        }
        return body;
    }

    /**
     * 本次请求不写操作日志。用于高频只读请求（如视频 Range 分片）自行降噪，
     * 只有标注了 {@link cn.zhangheng.record.http_server.annotation.OperationLog}
     * 的接口会读取该标记。
     */
    public void skipOperationLog() {
        this.operationLogSkipped = true;
    }

    public boolean isOperationLogSkipped() {
        return operationLogSkipped;
    }

    /**
     * 本次响应是否需要脱敏（null 表示处理器没有判定过）
     */
    public void setDesensitize(boolean desensitize) {
        this.desensitize = desensitize;
    }

    public Boolean getDesensitize() {
        return desensitize;
    }
}
