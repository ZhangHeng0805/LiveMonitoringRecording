package cn.zhangheng.record.health.check;

import cn.zhangheng.record.alert.AlertLevel;
import cn.zhangheng.record.bean.Setting;
import cn.zhangheng.record.health.HealthSnapshot;
import cn.zhangheng.record.health.RefreshHealthSnapshot;
import cn.zhangheng.record.health.RoomHealthCheck;
import cn.zhangheng.record.health.RoomHealthContext;
import com.zhangheng.util.TimeUtil;

import java.util.Date;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: 监听刷新健康检查。每个监听周期 RoomService 都会刷新一次直播间数据，
 * 这里在「连续失败达到阈值」或「长时间没有一次成功」时告警，并把最近一次失败原因一起发出去；
 * 恢复后补一条恢复通知，方便确认是一次抖动还是持续故障。
 */
public class ListenRefreshCheck implements RoomHealthCheck {

    /** 是否已经就「持续刷新失败」告警过，用于发恢复通知 */
    private boolean failureAlerted;
    private int lastFailures;
    private String lastError;

    @Override
    public String code() {
        return "listen-refresh";
    }

    @Override
    public boolean enabled(Setting setting) {
        return setting.isRefreshHealthEnabled();
    }

    @Override
    public int intervalSeconds(Setting setting) {
        return setting.getRefreshHealthIntervalSec();
    }

    @Override
    public void check(RoomHealthContext context) {
        HealthSnapshot snapshot = context.getSnapshot();
        if (snapshot == null) {
            return;
        }
        RefreshHealthSnapshot refresh = snapshot.getRefreshHealth();
        if (refresh == null || refresh.getAttempts() <= 0) {
            return;
        }
        Setting setting = context.getSetting();
        long now = context.getNow();
        int limit = Math.max(1, setting.getRefreshHealthFailureLimit());
        // 至少留出 3 个监听周期的余量，避免监听间隔本身较长时把正常节奏误判成超时
        long stallSec = Math.max(Math.max(60, setting.getRefreshHealthStallTimeoutSec()),
                Math.max(10, setting.getDelayIntervalSec()) * 3L);
        long stallMs = stallSec * 1000L;
        String room = snapshot.displayName();

        boolean neverSucceeded = refresh.getLastSuccessMs() <= 0;
        boolean stalled = refresh.getLastSuccessMs() > 0
                ? now - refresh.getLastSuccessMs() > stallMs
                : now - refresh.getFirstAttemptMs() > stallMs;
        // 一次刷新卡在网络上迟迟不返回（浏览器死锁、请求不超时）也按失败处理
        boolean stuck = refresh.isRunning() && now - refresh.getLastAttemptMs() > stallMs;
        boolean failing = refresh.getConsecutiveFailures() >= limit || stalled || stuck;

        if (!failing) {
            if (failureAlerted) {
                String prefix = lastFailures > 0
                        ? "此前连续刷新失败 " + lastFailures + " 次"
                        : "此前监听长时间没有刷新成功";
                context.alert(AlertLevel.INFO, "listen-refresh-recovered",
                        "监听刷新已恢复 · " + room,
                        prefix + "，最近一次失败原因：" + (lastError == null ? "-" : lastError) + "。\n"
                                + "最近一次成功刷新：" + time(refresh.getLastSuccessMs()) + "\n"
                                + "当前连续失败次数已低于阈值，监听继续。");
                failureAlerted = false;
                lastFailures = 0;
                lastError = null;
            }
            return;
        }

        AlertLevel level = neverSucceeded || refresh.getConsecutiveFailures() >= limit * 2
                ? AlertLevel.ERROR : AlertLevel.WARN;
        String trigger;
        if (stuck) {
            trigger = "本次刷新已经卡住超过 " + ((now - refresh.getLastAttemptMs()) / 1000) + " 秒仍未返回";
        } else if (stalled) {
            trigger = neverSucceeded
                    ? "本轮监听开始后一次都没有刷新成功"
                    : "已有超过 " + stallSec + " 秒没有一次刷新成功";
        } else {
            trigger = "连续刷新失败 " + refresh.getConsecutiveFailures() + " 次（阈值 " + limit + " 次）";
        }
        context.alert(level, "listen-refresh",
                "监听刷新异常 · " + room,
                trigger + "。\n"
                        + "累计尝试 " + refresh.getAttempts() + " 次，失败 " + refresh.getFailures() + " 次。\n"
                        + "平台：" + (snapshot.getPlatform() == null ? "-" : snapshot.getPlatform()) + "\n"
                        + "直播间：" + room + "\n"
                        + "最近失败时间：" + time(refresh.getLastFailureMs()) + "\n"
                        + "最近成功时间：" + (neverSucceeded ? "本轮监听内尚未成功过" : time(refresh.getLastSuccessMs())) + "\n"
                        + "最近失败原因：" + (refresh.getLastError() == null ? "-" : refresh.getLastError()) + "\n"
                        + "建议：优先检查 Cookie/登录态是否失效、是否被平台风控、页面结构是否改版；"
                        + "持续失败时状态可能停在上一轮，开播/下播都会漏判。");
        failureAlerted = true;
        lastFailures = refresh.getConsecutiveFailures();
        lastError = refresh.getLastError();
    }

    private String time(long ms) {
        return ms <= 0 ? "-" : TimeUtil.toTime(new Date(ms), "yyyy-MM-dd HH:mm:ss");
    }
}
