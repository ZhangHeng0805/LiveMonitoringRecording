package cn.zhangheng.lmr.http_server.handler;

import cn.hutool.core.util.StrUtil;
import cn.zhangheng.browser.factory.PlaywrightBrowserFactory;
import cn.zhangheng.common.setting.ConfigKit;
import cn.zhangheng.lmr.http_server.util.CheckUtils;
import cn.zhangheng.record.bean.Setting;
import cn.zhangheng.record.http_server.router.AnnotationHandler;
import cn.zhangheng.record.http_server.router.AuthPolicy;
import cn.zhangheng.record.http_server.router.Endpoint;
import cn.zhangheng.record.http_server.router.RateLimit;
import cn.zhangheng.record.http_server.router.RequestContext;
import cn.zhangheng.lmr.FileModeMain;
import cn.zhangheng.lmr.http_server.util.AuthResolvers;
import cn.zhangheng.lmr.service.CpolarToolStarter;
import cn.zhangheng.lmr.service.NetSpeedTestService;
import com.zhangheng.bean.Message;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/07/06 星期一 14:06
 * @version: 1.0
 * @description:
 */
public class InfoHandler extends AnnotationHandler {

    public InfoHandler(String prefix) {
        super(prefix, AuthResolvers.defaults());
    }

    /**
     * 线程池与监听上限：只读监控信息，普通令牌即可。
     * <p>
     * {@code runningCount} 是"正在监听的房间数"，也就是实际占用的监听名额，
     * 它与 {@code maxThreadSize} 的差值就是还能再新增几路。
     * 超限由服务端在新增/启动/恢复时直接拦下（{@code FileModeMain}），不依赖前端先查一次再决定。
     */
    @Endpoint(value = "/getThread", auth = AuthPolicy.NORMAL)
    public void getThread(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        ThreadPoolExecutor threadPool = FileModeMain.getThreadPool();
        int corePoolSize = threadPool.getCorePoolSize();
        int activeCount = threadPool.getActiveCount();
        // 线程池的 activeCount 会把"提交监听文件"这类短任务也算进去，不能直接当监听数
        int runningCount = FileModeMain.runningCount();
        int maxMonitorThreads = ConfigKit.get(Setting.class).getMaxMonitorThreads();
        Map<String, Integer> res = new HashMap<>();
        res.put("corePoolSize", corePoolSize);
        res.put("activeCount", activeCount);
        res.put("runningCount", runningCount);
        res.put("maxThreadSize", maxMonitorThreads);
        msg.setData(res);
        msg.setMessage(StrUtil.format("正在监听 {} 路，监听上限 {} 路（核心线程数 {}，正在工作的线程数 {}）",
                runningCount, maxMonitorThreads, corePoolSize, activeCount));
    }

    /**
     * 面板「浏览器组件」：Playwright/Chromium 运行状态、上下文列表与组件信息
     * 只读接口，普通令牌即可；组件信息按鉴权等级脱敏：
     * 只有本请求携带秘钥令牌（即已通过操作秘钥验证）才返回完整信息，否则版本/路径打码。
     */
    @Endpoint(value = "/browser", match = Endpoint.Match.EXACT, auth = AuthPolicy.NORMAL)
    public void browser(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        // 双保险：鉴权等级和请求自带的秘钥令牌必须同时成立才返回完整信息，缺一即脱敏
        msg.setData(PlaywrightBrowserFactory.statusSnapshot(CheckUtils.needDesensitize(ctx)));
        msg.setMessage("浏览器组件状态获取成功");
    }

    /**
     * 面板「内网穿透组件」：cpolar 是否配置/运行、公网映射地址、Git 同步状态
     * 只读接口，普通令牌即可；本地路径类信息按鉴权等级脱敏（需本请求携带秘钥令牌才返回真实值）
     */
    @Endpoint(value = "/cpolar", match = Endpoint.Match.EXACT, auth = AuthPolicy.NORMAL)
    public void cpolar(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        msg.setData(CpolarToolStarter.statusSnapshot(CheckUtils.needDesensitize(ctx)));
        msg.setMessage("内网穿透组件状态获取成功");
    }

    /**
     * 带宽测速：不带参数只回上次结果（组件徽标轮询用，不产生流量）；
     * run=true 时用多条连接从公网静态文件实测下行速度，并按并发录制路数推荐画质。
     * 测速会占用本机下行带宽并按 IP 限流（server.api.speedTestPerMinute），
     * 归到私密接口：只认秘钥令牌，避免普通访客反复刷测速占用带宽。
     */
    @Endpoint(value = "/speedTest", match = Endpoint.Match.EXACT, auth = AuthPolicy.PRIVATE)
    @RateLimit(configKey = "server.api.speedTestPerMinute", limit = 6)
    public void speedTest(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        Map<String, String> query = ctx.query();
        boolean run = "true".equalsIgnoreCase(query.get("run"));
        if (!run) {
            msg.setData(NetSpeedTestService.statusSnapshot());
            msg.setMessage("已返回上次测速结果");
            return;
        }
        Map<String, Object> result = NetSpeedTestService.run();
        msg.setData(result);
        if (Boolean.TRUE.equals(result.get("success"))) {
            msg.setMessage("测速完成");
        } else {
            msg.setCode(1);
            msg.setTitle("带宽测速失败");
            msg.setMessage(String.valueOf(result.get("message")));
        }
    }


}
