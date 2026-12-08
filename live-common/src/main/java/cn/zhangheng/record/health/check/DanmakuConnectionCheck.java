package cn.zhangheng.record.health.check;

import cn.zhangheng.record.alert.AlertLevel;
import cn.zhangheng.record.bean.Setting;
import cn.zhangheng.record.health.HealthSnapshot;
import cn.zhangheng.record.health.RoomHealthCheck;
import cn.zhangheng.record.health.RoomHealthContext;

import java.util.concurrent.TimeUnit;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: 弹幕连接健康检查：
 * <ul>
 *     <li>已开播、已开启弹幕记录，但迟迟连不上（客户端线程已退出会升级为 ERROR）；</li>
 *     <li>连接还在，但长时间收不到任何数据（心跳回复也算数据），TCP 可能已经假死。</li>
 * </ul>
 * 异常时可自动重连，每场次最多 3 次、间隔 5 分钟。
 */
public class DanmakuConnectionCheck implements RoomHealthCheck {

    private static final int MAX_RECONNECT_PER_SESSION = 3;
    private static final long RECONNECT_GAP_MS = TimeUnit.MINUTES.toMillis(5);

    private long disconnectedSinceMs;
    private long connectedSinceMs;
    private long lastActiveMs;
    private long lastReconnectMs;
    private int stallCount;
    private int disconnectAlerts;
    private int reconnectAttempt;

    @Override
    public String code() {
        return "danmaku";
    }

    @Override
    public boolean enabled(Setting setting) {
        return setting.isDanmakuHealthEnabled();
    }

    @Override
    public int intervalSeconds(Setting setting) {
        return setting.getDanmakuHealthIntervalSec();
    }

    public int getStallCount() {
        return stallCount;
    }

    public int getReconnectAttempt() {
        return reconnectAttempt;
    }

    @Override
    public void reset() {
        disconnectedSinceMs = 0;
        connectedSinceMs = 0;
        lastActiveMs = 0;
        lastReconnectMs = 0;
        stallCount = 0;
        disconnectAlerts = 0;
        reconnectAttempt = 0;
    }

    @Override
    public void check(RoomHealthContext context) {
        HealthSnapshot snapshot = context.getSnapshot();
        if (snapshot == null) {
            return;
        }
        if (!snapshot.isLiving() || !snapshot.isDanmakuEnabled()) {
            // 下播或没开弹幕记录：状态清零，下一场重新给 3 次重连机会
            reset();
            return;
        }
        Setting setting = context.getSetting();
        long now = context.getNow();
        String room = snapshot.displayName();
        String state = snapshot.getDanmakuState() == null ? "-" : snapshot.getDanmakuState();

        if (!snapshot.isDanmakuConnected()) {
            if (disconnectedSinceMs <= 0) {
                disconnectedSinceMs = now;
            }
            long timeout = Math.max(30, setting.getDanmakuHealthStartupTimeoutSec()) * 1000L;
            if (now - disconnectedSinceMs > timeout) {
                disconnectAlerts++;
                boolean threadDead = !snapshot.isDanmakuRunning();
                boolean reconnected = tryReconnect(context, setting, now, snapshot, "连接未建立");
                AlertLevel level = threadDead || disconnectAlerts >= 2 ? AlertLevel.ERROR : AlertLevel.WARN;
                String note;
                if (reconnected) {
                    note = "已触发自动重连弹幕（本场次第 " + reconnectAttempt + " 次）。";
                } else if (!setting.isDanmakuHealthAutoReconnect()) {
                    note = "未开启自动重连，请手动检查弹幕开关、网络与 Cookie。";
                } else if (threadDead) {
                    note = "弹幕客户端线程已退出，请检查网络与 Cookie（自动重连已达上限或冷却中）。";
                } else {
                    note = "客户端仍在重试；若持续连不上，请检查网络、Cookie 或平台风控。";
                }
                context.alert(level, "danmaku-disconnect",
                        "弹幕连接异常 · " + room,
                        "已开播且弹幕记录已开启，但超过 " + (timeout / 1000) + " 秒仍未建立可用连接。\n"
                                + "状态：" + state + "\n" + note);
            }
            stallCount = 0;
            return;
        }
        disconnectedSinceMs = 0;
        disconnectAlerts = 0;

        // 连接还在，但长时间收不到任何数据：TCP 可能已经假死，断线重连才能救
        long connectedSince = snapshot.getDanmakuConnectedSinceMs();
        long lastActive = snapshot.getDanmakuLastActiveMs();
        long baseline = lastActive > 0 ? lastActive : connectedSince;
        if (connectedSince != connectedSinceMs || lastActiveMs <= 0) {
            // 新的一路连接：重建基线
            connectedSinceMs = connectedSince;
            lastActiveMs = baseline > 0 ? baseline : now;
            stallCount = 0;
            return;
        }
        if (lastActive > lastActiveMs) {
            lastActiveMs = lastActive;
            stallCount = 0;
            return;
        }
        long window = Math.max(60, setting.getDanmakuHealthStallWindowSec()) * 1000L;
        if (now - lastActiveMs <= window) {
            return;
        }
        long silentSec = (now - lastActiveMs) / 1000;
        lastActiveMs = now;
        stallCount++;
        boolean reconnected = tryReconnect(context, setting, now, snapshot, "长时间无数据");
        AlertLevel level = stallCount >= 2 ? AlertLevel.ERROR : AlertLevel.WARN;
        String note;
        if (reconnected) {
            note = "已触发自动重连弹幕（本场次第 " + reconnectAttempt + " 次）。";
        } else if (!setting.isDanmakuHealthAutoReconnect()) {
            note = "未开启自动重连，请手动检查弹幕是否还在记录。";
        } else {
            note = "未重复重连（冷却中或本场次已达上限），请手动检查弹幕是否还在记录。";
        }
        context.alert(level, "danmaku-stall",
                "弹幕连接疑似假死 · " + room,
                "弹幕连接看起来还在，但已经 " + silentSec + " 秒没有收到任何数据（含心跳回复）。\n"
                        + "状态：" + state + "\n" + note);
    }

    /**
     * 自动重连：每个场次最多 3 次、间隔 5 分钟
     */
    private boolean tryReconnect(RoomHealthContext context, Setting setting, long now,
                                 HealthSnapshot snapshot, String reason) {
        if (!setting.isDanmakuHealthAutoReconnect()) {
            return false;
        }
        if (reconnectAttempt >= MAX_RECONNECT_PER_SESSION) {
            return false;
        }
        if (lastReconnectMs > 0 && now - lastReconnectMs < RECONNECT_GAP_MS) {
            return false;
        }
        reconnectAttempt++;
        lastReconnectMs = now;
        context.restartDanmaku();
        return true;
    }
}
