package cn.zhangheng.lmr.http_server.handler;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import cn.zhangheng.common.setting.ConfigKit;
import cn.zhangheng.lmr.http_server.util.AuthResolvers;
import cn.zhangheng.record.alert.AlertService;
import cn.zhangheng.record.bean.Setting;
import cn.zhangheng.record.health.RiskControlMonitor;
import cn.zhangheng.record.health.RoomHealthMonitor;
import cn.zhangheng.record.http_server.annotation.OperationLog;
import cn.zhangheng.record.http_server.router.AnnotationHandler;
import cn.zhangheng.record.http_server.router.AuthPolicy;
import cn.zhangheng.record.http_server.router.Endpoint;
import cn.zhangheng.record.http_server.router.RequestContext;
import com.zhangheng.bean.Message;
import com.zhangheng.util.ThrowableUtil;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: 告警接口：查看各渠道配置、录制与弹幕连接健康检查状态，发一条测试告警验证连通性。
 * 状态查询走普通令牌（页面展示），测试发送走私密令牌（会真的往外部渠道推消息，不能公开）。
 */
public class AlertHandler extends AnnotationHandler {

    public AlertHandler(String prefix) {
        super(prefix, AuthResolvers.defaults());
    }

    /**
     * 告警运行状态：开关、级别、冷却、各渠道是否已配置、当前纳入健康检查的房间
     */
    @Endpoint(value = "/status", match = Endpoint.Match.EXACT, auth = AuthPolicy.NORMAL)
    public void status(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        Setting setting = setting();
        AlertService service = new AlertService(setting);
        Map<String, Object> data = new LinkedHashMap<>(service.status());
        data.put("healthEnabled", setting.isRecordHealthEnabled());
        data.put("healthIntervalSec", setting.getRecordHealthIntervalSec());
        data.put("danmakuHealthEnabled", setting.isDanmakuHealthEnabled());
        data.put("danmakuHealthIntervalSec", setting.getDanmakuHealthIntervalSec());
        data.put("refreshHealthEnabled", setting.isRefreshHealthEnabled());
        data.put("refreshHealthIntervalSec", setting.getRefreshHealthIntervalSec());
        data.put("refreshHealthFailureLimit", setting.getRefreshHealthFailureLimit());
        data.put("refreshHealthStallTimeoutSec", setting.getRefreshHealthStallTimeoutSec());
        // 把风控暂停状态并进每个房间条目，前端房间卡片按 key 直接取，不用再单独比对两份数据
        List<Map<String, Object>> healthRooms = RoomHealthMonitor.get().describe();
        for (Map<String, Object> item : healthRooms) {
            Map<String, Object> risk = RiskControlMonitor.roomRisk((String) item.get("key"));
            item.put("riskPaused", risk.get("paused"));
            item.put("riskRemainSec", risk.get("remainSec"));
            item.put("riskUntilMs", risk.get("untilMs"));
            item.put("riskReason", risk.get("reason"));
            item.put("riskStrikes", risk.get("strikes"));
            item.put("riskConsecutive", risk.get("consecutive"));
        }
        data.put("healthRooms", healthRooms);
        // 平台级拦截比例与降频状态，健康总览顶部展示
        data.put("risk", RiskControlMonitor.snapshot());
        msg.setData(data);
        msg.setMessage("告警状态获取成功");
    }

    /**
     * 发一条测试告警（同步等待结果），用于确认渠道地址是否可用
     * 请求体可选：{"title":"...","content":"..."}
     */
    @OperationLog(value = "发送测试告警", module = "通知告警", includeBody = true)
    @Endpoint(value = "/test", match = Endpoint.Match.EXACT, auth = AuthPolicy.PRIVATE, methods = {"POST"})
    public void test(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        Setting setting = setting();
        String title = "告警渠道连通性测试";
        String content = "这是一条来自「" + cn.zhangheng.record.bean.Constant.Application + "」的测试告警，收到即表示该渠道配置可用。";
        try {
            String body = ctx.body();
            if (StrUtil.isNotBlank(body) && JSONUtil.isTypeJSON(body)) {
                JSONObject json = JSONUtil.parseObj(body);
                if (StrUtil.isNotBlank(json.getStr("title"))) {
                    title = json.getStr("title");
                }
                if (StrUtil.isNotBlank(json.getStr("content"))) {
                    content = json.getStr("content");
                }
            }
        } catch (Exception ignored) {
        }
        try {
            List<String> results = new AlertService(setting).sendTest(title, content);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("results", results);
            msg.setData(data);
            msg.setMessage(results.toString());
        } catch (Exception e) {
            msg.setCode(1);
            msg.setMessage("测试告警发送失败：" + ThrowableUtil.getAllCauseMessage(e));
        }
    }

    private Setting setting() {
        return ConfigKit.get(Setting.class);
    }
}
