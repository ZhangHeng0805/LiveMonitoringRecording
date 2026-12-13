package cn.zhangheng.bilibili.service;

import cn.zhangheng.bilibili.bean.BiliRoom;
import cn.zhangheng.bilibili.danmaku.BiliDanmakuClient;
import cn.zhangheng.record.health.DanmakuHealthSnapshot;
import cn.zhangheng.record.subtitle.AssGenerator;
import cn.zhangheng.record.util.LogUtil;
import cn.hutool.core.util.StrUtil;
import com.zhangheng.util.TimeUtil;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Date;

/**
 * B 站直播弹幕记录服务。
 *
 * <p>与抖音保持一致：普通弹幕写入「聊天弹幕.log」，进场/礼物/点赞等写入「弹幕日志.log」，
 * 停止时把聊天弹幕转换成可直接叠加到录屏的 ASS 字幕。</p>
 */
@Slf4j
public class BiliSubtitleService {
    private final BiliRoom room;
    private BiliDanmakuClient client;
    private LogUtil subtitleLog;
    private LogUtil chatLog;
    /** 本场次是否应保持弹幕连接：startSubtitle 成功后置真，stopSubtitle 后置假，供健康检查判断 */
    private volatile boolean expected;

    public BiliSubtitleService(BiliRoom room) {
        this.room = room;
    }

    public void startSubtitle() {
        startSubtitle(false);
    }

    /**
     * @param force true 表示手动开启，忽略全局 record.openSubtitle 开关（不改配置，仅在本次直播内生效）
     */
    public synchronized void startSubtitle(boolean force) {
        if (!room.isLiving()) {
            log.debug("B站直播间未开播，跳过弹幕记录：{}", room.getNickname());
            return;
        }
        if (client != null && client.isRunning()) {
            return;
        }
        if (!force && (room.getSetting() == null || !room.getSetting().isOpenSubtitle())) {
            return;
        }
        if (room.getStartTime() == null) {
            room.setStartTime(new Date());
        }
        if (subtitleLog == null || chatLog == null) {
            String timePrefix = TimeUtil.toTime(new Date(), "yyyy-MM-dd HH-mm-ss");
            try {
                if (subtitleLog == null) {
                    subtitleLog = new LogUtil(room, timePrefix + "弹幕日志.log");
                }
                if (chatLog == null) {
                    chatLog = new LogUtil(room, timePrefix + "聊天弹幕.log");
                }
            } catch (IOException e) {
                log.error("B站弹幕日志生成失败！", e);
            }
        }
        if (subtitleLog == null || chatLog == null) {
            log.error("B站弹幕日志未创建成功，取消本次弹幕监听：{}", room.getNickname());
            return;
        }

        client = new BiliDanmakuClient(room, new BiliDanmakuClient.Listener() {
            @Override
            public void onOpen() {
                write(subtitleLog, room.getRoomKey() + "-" + room.getNickname() + " 直播弹幕连接成功！");
            }

            @Override
            public void onChat(String text) {
                write(chatLog, text);
            }

            @Override
            public void onEvent(String text) {
                write(subtitleLog, text);
            }

            @Override
            public void onFollowers(int fans) {
                write(subtitleLog, "【粉丝数】" + fans);
            }

            @Override
            public void onLiveEnd() {
                stopSubtitle();
            }
        });
        room.setSubtitleRunning(true);
        client.start();
        expected = true;
        // 面板徽标：带 SESSDATA 说明用的是登录态 Cookie，否则是游客 Cookie（B 站没有账号租约，不存在抢号）
        room.setDanmakuAccount(hasLoginCookie(room.getCookie()) ? "LOGIN" : "GUEST");
        log.info("开启B站弹幕日志记录：{}（{}）", room.getNickname(),
                "LOGIN".equals(room.getDanmakuAccount()) ? "登录账号" : "游客");
    }

    /**
     * Cookie 里带有效 SESSDATA 才算登录态；B 站游客 Cookie 只有 buvid 之类的指纹项，没有 SESSDATA。
     */
    private static boolean hasLoginCookie(String cookie) {
        if (StrUtil.isBlank(cookie)) {
            return false;
        }
        for (String part : cookie.split(";")) {
            String item = part.trim();
            if (item.startsWith("SESSDATA=") && item.length() > "SESSDATA=".length()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 本场聊天弹幕日志路径；没开始或已经关闭返回 null（录制侧开录时会快照）
     */
    public java.nio.file.Path getChatLogPath() {
        LogUtil chat = chatLog;
        return chat == null ? null : chat.getLogPath();
    }

    public synchronized void stopSubtitle() {
        expected = false;
        BiliDanmakuClient c = client;
        client = null;
        if (c != null) {
            c.stop();
        }
        room.setSubtitleRunning(false);
        room.setDanmakuAccount(null);

        LogUtil chat = chatLog;
        chatLog = null;
        LogUtil subtitle = subtitleLog;
        subtitleLog = null;
        if (chat != null) {
            try {
                Path logPath = chat.getLogPath();
                chat.close();
                if (Files.exists(logPath) && Files.size(logPath) > 0) {
                    new AssGenerator(10, logPath.toString()).generate();
                    log.info("B站弹幕日志已转换为字幕：{}", logPath);
                }
            } catch (IOException e) {
                log.error("B站弹幕日志转换成字幕文件失败", e);
            }
        }
        if (subtitle != null) {
            subtitle.close();
        }
    }

    public boolean isRunning() {
        return (client != null && client.isRunning()) || room.isSubtitleRunning();
    }

    /**
     * 弹幕连接健康状态（只读内存字段，供健康检查线程调用）
     */
    public DanmakuHealthSnapshot health() {
        DanmakuHealthSnapshot health = new DanmakuHealthSnapshot();
        BiliDanmakuClient c = client;
        boolean running = c != null && c.isRunning();
        boolean connected = c != null && c.isConnected();
        health.setEnabled(expected || running);
        health.setRunning(running);
        health.setConnected(connected);
        health.setConnectedSinceMs(c == null ? 0L : c.getConnectedSinceMs());
        health.setLastActiveMs(c == null ? 0L : c.getLastMessageMs());
        health.setReconnectCount(c == null ? 0 : c.getReconnectCount());
        if (!expected && !running) {
            health.setState("未开启");
        } else if (connected) {
            health.setState("已连接");
        } else if (running) {
            int reconnects = c.getReconnectCount();
            health.setState(reconnects > 0 ? "连接中（已重连 " + reconnects + " 次）" : "连接中");
        } else {
            health.setState("连接已断开");
        }
        return health;
    }

    /**
     * 弹幕连接假死/断线后的自愈：线程还活着就断开当前 WebSocket 交给内层重连，
     * 线程已退出则按强制开启重建客户端（不改配置、不重建日志文件）。
     */
    public void restartConnection() {
        BiliDanmakuClient c = client;
        if (c != null && c.isRunning()) {
            c.forceReconnect();
            return;
        }
        if (expected && room.isLiving()) {
            startSubtitle(true);
        }
    }

    private void write(LogUtil logUtil, String text) {
        if (logUtil == null || text == null || text.isEmpty()) return;
        logUtil.highLog(TimeUtil.getNowTime() + " - " + text);
    }
}
