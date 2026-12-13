package cn.zhangheng.douyin.service;

import cn.zhangheng.douyin.bean.DouYinRoomCounter;
import cn.zhangheng.douyin.bean.DouYinRoom;
import cn.zhangheng.douyin.browser.DouYinAccountPool;
import cn.zhangheng.douyin.browser.DouYinWebcast;
import cn.zhangheng.record.health.DanmakuHealthSnapshot;
import cn.zhangheng.record.subtitle.AssGenerator;
import cn.zhangheng.record.DouyinMessageOuter;
import cn.zhangheng.record.MessageListener;
import cn.zhangheng.record.SocketListener;
import cn.zhangheng.record.util.LogUtil;
import com.zhangheng.util.TimeUtil;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Response;
import okhttp3.WebSocket;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/10/07 星期三 11:21
 * @version: 1.0
 * @description:
 */
@Slf4j
public class DouYinSubtitleService {
    private final DouYinRoom room;
    private DouYinWebcast webcast = null;
    private LogUtil subtitleLog = null;//弹幕日志
    private LogUtil chatLog = null;//聊天日志
    private Long startTime = null;
    /** 本场次是否应保持弹幕连接：startSubtitle 成功后置真，stopSubtitle 后置假，供健康检查判断 */
    private volatile boolean expected;

    public DouYinSubtitleService(DouYinRoom room) {
        this.room = room;
    }


    public void startSubtitle() {
        startSubtitle(false);
    }

    /**
     * 是否正在弹幕录制：把“已创建但还没连上 wss”的启动阶段也算作开启，
     * 避免自动开启后状态延迟导致按钮误显示为未开启。
     */
    public boolean isRunning() {
        return (webcast != null && webcast.isRunning()) || room.isSubtitleRunning();
    }

    /**
     * @param force true 表示手动开启，忽略房间设置里的 openSubtitle 开关（不改配置，仅在本次直播内生效）
     */
    public synchronized void startSubtitle(boolean force) {
        if (!room.isLiving()) return;
        if (webcast != null && webcast.isRunning()) return;
        if (force || room.getSetting().isOpenSubtitle()) {
            if (room.getCounter() == null) {
                room.setCounter(new DouYinRoomCounter());
            }
            webcast = new DouYinWebcast(room);
        }
        if (webcast == null || webcast.isRunning()) return;
        // 手动开弹幕时房间可能还没走开播刷新，这里补一次抢账号；已租到的账号原样返回
        DouYinAccountPool.acquireFor(room);
        if (subtitleLog == null || chatLog == null) {
            try {
                String timePrefixName = TimeUtil.toTime(room.getStartTime(), "yyyy-MM-dd HH-mm-ss");
                if (subtitleLog == null) subtitleLog = new LogUtil(room, timePrefixName + "弹幕日志.log");
                if (chatLog == null) chatLog = new LogUtil(room, timePrefixName + "聊天弹幕.log");
            } catch (IOException e) {
                log.error("弹幕日志生成失败！", e);
            }
        }

        webcast.setMessageListener(new MessageListener() {
            @Override
            public void chat(String info, DouyinMessageOuter.ChatMessage msg) {
                chatLog.highLog(info);
            }

            @Override
            public void member(String info, DouyinMessageOuter.MemberMessage msg) {
                String x = "【进场】" + info;
                subtitleLog.highLog(x);
            }

            @Override
            public void gift(String info, DouyinMessageOuter.GiftMessage msg) {
                String x = "【礼物】" + info;
                subtitleLog.highLog(x);
                room.getCounter().setTotalGift(info);
            }

            @Override
            public void like(String info, DouyinMessageOuter.LikeMessage msg) {
                String x = "【点赞】" + info;
                room.setLikeCount(msg.getTotal());
                subtitleLog.highLog(x);
            }

            @Override
            public void social(String info, DouyinMessageOuter.SocialMessage msg) {
                String x = "【关注】" + info;
                subtitleLog.highLog(x);
            }

            @Override
            public void stats(String info, DouyinMessageOuter.RoomUserSeqMessage msg) {
                String x = "【统计】" + info;
                room.setTotalUserStr(msg.getTotalUser() + "");
                subtitleLog.highLog(x);
            }

            @Override
            public void online(String info, DouyinMessageOuter.RoomStatsMessage msg) {
                String x = "【在线】" + info;
                long total = msg.getTotal();
                if (total > 0) {
                    room.setUserCountStr(total + "");
                    room.getCounter().setMaxOnlineUsers(total);
                }
                subtitleLog.highLog(x);
            }

            @Override
            public void roomRank(String info, DouyinMessageOuter.RoomRankMessage msg) {
                String x = "【排名】" + info;
                subtitleLog.highLog(x);
            }

            @Override
            public void control(String info, DouyinMessageOuter.ControlMessage msg) {
                String x = "【状态】" + info;
                x += room.getCounter().toString();
                subtitleLog.highLog(x);
                if (msg.getStatus() == 3) {
                    stopSubtitle();
                }
            }
        });

        webcast.setSocketListener(new SocketListener() {
            @Override
            public void onOpen(WebSocket ws, Response response) {
                subtitleLog.log(room.getRoomKey() + "-" + room.getNickname() + " 直播弹幕连接成功！");
                if (startTime == null) {
                    startTime = System.currentTimeMillis();
                }
            }
        });
        webcast.start();
        expected = true;
//        log.info("开启弹幕日志记录!{}", subtitleLog.getLogPath());
    }

    /**
     * 本场聊天弹幕日志路径；没开始或已经关闭返回 null（录制侧开录时会快照）
     */
    public Path getChatLogPath() {
        LogUtil chat = chatLog;
        return chat == null ? null : chat.getLogPath();
    }

    public synchronized void stopSubtitle() {
        expected = false;
        if (webcast != null && webcast.isRunning() && subtitleLog != null) {
            webcast.stop();
            chatLog.close();
            subtitleLog.close();
            log.info("关闭弹幕日志记录!{}", subtitleLog.getLogPath());
            try {
                Path logPath = chatLog.getLogPath();
                if (Files.exists(logPath)) {
                    new AssGenerator(10, logPath.toString()).generate();
                }
            } catch (IOException e) {
                log.error("弹幕日志转换成字幕文件失败", e);
            } finally {
                webcast = null;
                chatLog = null;
                subtitleLog = null;
            }
        }
        // 弹幕结束 = 本场监听结束，账号在这里才归还给账号池（下一场再重新抢）
        DouYinAccountPool.releaseFor(room);
    }

    /**
     * 弹幕连接健康状态（只读内存字段，供健康检查线程调用）
     */
    public DanmakuHealthSnapshot health() {
        DanmakuHealthSnapshot health = new DanmakuHealthSnapshot();
        DouYinWebcast w = webcast;
        boolean running = w != null && w.isRunning();
        boolean connected = w != null && w.isConnected();
        health.setEnabled(expected || running || room.isSubtitleRunning());
        health.setRunning(running);
        health.setConnected(connected);
        health.setConnectedSinceMs(w == null ? 0L : w.getConnectedSinceMs());
        health.setLastActiveMs(w == null ? 0L : w.getLastMessageMs());
        String account = w == null ? null : accountLabel(w.getAccountMode());
        if (!expected && !running) {
            health.setState("未开启");
        } else if (connected) {
            health.setState(account == null ? "已连接" : "已连接（" + account + "）");
        } else if (running) {
            health.setState(account == null ? "连接中" : "连接中（" + account + "）");
        } else {
            health.setState("连接已断开");
        }
        // 少数情况下房间是先起弹幕、后拿到账号（比如手动开启弹幕时账号才空出来），这里顺带补一次升级
        if (w != null) {
            w.tryUpgradeToLogin();
        }
        return health;
    }

    private static String accountLabel(DouYinWebcast.AccountMode mode) {
        return mode == null ? null : mode.getLabel();
    }

    /**
     * 弹幕连接假死/断线后的自愈：线程还活着就重建 WebSocket，线程已退出则按强制开启重新拉起。
     * 复用已有弹幕日志，不会把本场日志切段。
     */
    public void restartConnection() {
        DouYinWebcast w = webcast;
        if (w != null && w.isRunning()) {
            w.forceReconnect();
            return;
        }
        if (expected && room.isLiving()) {
            startSubtitle(true);
        }
    }
}
