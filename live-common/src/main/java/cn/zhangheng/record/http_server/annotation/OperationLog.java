package cn.zhangheng.record.http_server.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 标记需要记录“操作日志”的注解式 API 方法。
 *
 * <p>加在需要审计的 API 方法上，通常是会改变系统状态的操作接口（启动/停止监听、
 * 增删房间、保存配置、恢复/删除回收站文件等）；少量敏感只读接口（如作品解析、
 * 录制文件浏览/下载）也可以按需标注。纯查询接口不要加。</p>
 *
 * <pre>
 * &#64;OperationLog(value = "启动/停止监听", module = "直播监听")
 * &#64;Endpoint(value = "/monitor", auth = AuthPolicy.PRIVATE)
 * public void monitor(RequestContext ctx) { ... }
 * </pre>
 *
 * @author: ZhangHeng
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface OperationLog {

    /**
     * 操作名称，直接写入操作日志，例如“启动/停止监听”。
     */
    String value();

    /**
     * 所属模块，留空时使用 Handler 类名。
     */
    String module() default "";

    /**
     * 是否把请求体写入日志。默认关闭，避免配置内容、Cookie、令牌等敏感信息落盘。
     */
    boolean includeBody() default false;
}
