package cn.zhangheng.bilibili.service;

import cn.zhangheng.bilibili.bean.BiliRoom;
import cn.zhangheng.bilibili.danmaku.BiliDanmakuClient;
import cn.zhangheng.record.subtitle.AssGenerator;
import cn.zhangheng.record.util.LogUtil;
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
        log.info("开启B站弹幕日志记录：{}", room.getNickname());
    }

    public synchronized void stopSubtitle() {
        BiliDanmakuClient c = client;
        client = null;
        if (c != null) {
            c.stop();
        }
        room.setSubtitleRunning(false);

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

    private void write(LogUtil logUtil, String text) {
        if (logUtil == null || text == null || text.isEmpty()) return;
        logUtil.highLog(TimeUtil.getNowTime() + " - " + text);
    }
}
