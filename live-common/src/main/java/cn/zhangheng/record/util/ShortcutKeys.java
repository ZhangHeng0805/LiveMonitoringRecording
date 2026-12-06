package cn.zhangheng.record.util;

import cn.hutool.core.util.StrUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.*;
import java.awt.datatransfer.Clipboard;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.StringSelection;
import java.awt.event.KeyEvent;
import java.util.concurrent.TimeUnit;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/03/25 星期二 10:27
 * @version: 1.0
 * @description: 快捷键操作
 */
public class ShortcutKeys {

    private static final Logger log = LoggerFactory.getLogger(ShortcutKeys.class);

    public static void main(String[] args) throws AWTException, InterruptedException {
//        Robot robot = new Robot();
//        startObsRecording(robot);
//        stopObsRecording(robot);
        wechatSendMsg( "文件传输助手", "123");
//        execute("ctrl+2");
//        setClipboardString("你好");
//        execute("ctrl+v,ctrl+enter");
    }


    /**
     * 关闭程序
     *
     */
    public static void shutdownProgram() {
        //关闭程序 快捷键alt+F4
        execute("alt+f4");
    }

    /**
     * 微信发消息
     * <p>
     * 微信搜索是模糊匹配，结果列表第一项还是「搜一搜」，直接回车会进搜索聚合页而不是联系人。
     * 这里按「清空旧关键词 → 整段粘贴 → 等结果稳定 → 跳过搜一搜 → 打开会话 → 校验输入框」的顺序操作，
     * 校验不通过就中止并返回 false，宁可不发也不能把告警发错人。
     *
     * @param user 联系人备注名 / 昵称 / 微信号，建议填唯一备注
     * @param msg  消息内容
     * @return 是否确认已进入该联系人的会话并发送
     */
    public static boolean wechatSendMsg(String user, String msg) throws InterruptedException {
        return wechatSendMsg(user, msg, 1);
    }

    /**
     * @param skipItems 搜索结果里「搜一搜」等非联系人条目的数量，默认 1：按一次下方向键跳到第一个联系人
     */
    public static boolean wechatSendMsg(String user, String msg, int skipItems) throws InterruptedException {
        if (StrUtil.isBlank(user) || StrUtil.isBlank(msg)) {
            log.warn("微信客户端通知跳过：联系人或消息为空");
            return false;
        }
        log.info("微信客户端发送消息 -> {}：{}", user, msg);
        // 打开微信并聚焦搜索
        execute("ctrl+alt+w");
        TimeUnit.MILLISECONDS.sleep(900);
        execute("ctrl+f");
        TimeUnit.MILLISECONDS.sleep(400);
        // 清空上一次残留的搜索关键词，否则新旧关键词会拼在一起搜到别的人
        execute("ctrl+a");
        TimeUnit.MILLISECONDS.sleep(100);
        execute("backspace");
        TimeUnit.MILLISECONDS.sleep(150);
        // 整段粘贴，避免中文输入法逐字上屏时被搜索联想打断
        setClipboardString(user);
        execute("ctrl+v");
        // 等搜索结果稳定再操作：第一项是「搜一搜」，直接回车会进搜索聚合页，
        // 先按 direction 下键跳过这些非联系人条目，把焦点移到第一个联系人再回车
        TimeUnit.MILLISECONDS.sleep(1500);
        int skip = Math.max(0, Math.min(5, skipItems));
        for (int i = 0; i < skip; i++) {
            execute("down");
            TimeUnit.MILLISECONDS.sleep(150);
        }
        execute("enter");
        TimeUnit.MILLISECONDS.sleep(700);

        // 粘贴消息后回读输入框：能读回同样内容说明确实进了聊天窗口，而不是停在搜索框
        setClipboardString(msg);
        execute("ctrl+v");
        TimeUnit.MILLISECONDS.sleep(350);
        // 清空剪切板再复制，确保读到的是输入框内容而不是上一步残留的 msg
        setClipboardString("");
        execute("ctrl+a");
        execute("ctrl+c");
        TimeUnit.MILLISECONDS.sleep(200);
        String typed = getClipboardString();
        if (!msg.equals(typed)) {
            log.warn("微信客户端发送中止：没有进入[{}]的聊天窗口（可能搜到了群聊/聊天记录或没有匹配结果），本条不发送",
                    user);
            execute("esc");
            shutdownProgram();
            return false;
        }
        // 发送（微信默认回车发送）
        execute("enter");
        TimeUnit.MILLISECONDS.sleep(400);
        // 关闭微信
        shutdownProgram();
        return true;
    }

    /**
     * 打开obs软件
     *
     * @param robot
     */
    public static void openObs(Robot robot) {
        //快捷键ctrl+alt+O
        robot.keyPress(KeyEvent.VK_CONTROL);
        robot.keyPress(KeyEvent.VK_ALT);
        robot.keyPress(KeyEvent.VK_O);
        robot.delay(200);
        robot.keyRelease(KeyEvent.VK_CONTROL);
        robot.keyRelease(KeyEvent.VK_ALT);
        robot.keyRelease(KeyEvent.VK_O);
        robot.delay(200);
    }

    /**
     * 开始obs录屏
     *
     * @param robot
     */
    public static void startObsRecording(Robot robot) {
        robot.keyPress(KeyEvent.VK_CONTROL);
        robot.keyPress(KeyEvent.VK_1);
        robot.delay(200);
        robot.keyRelease(KeyEvent.VK_CONTROL);
        robot.keyRelease(KeyEvent.VK_1);
        robot.delay(200);
    }

    /**
     * 停止obs录屏
     *
     * @param robot
     */
    public static void stopObsRecording(Robot robot) {
        robot.keyPress(KeyEvent.VK_CONTROL);
        robot.keyPress(KeyEvent.VK_2);
        robot.delay(200);
        robot.keyRelease(KeyEvent.VK_CONTROL);
        robot.keyRelease(KeyEvent.VK_2);
        robot.delay(200);
    }

    private static final ShortcutExecutor executor = new ShortcutExecutor();

    /**
     * 快捷键组合执行，多个组合之间逗号分割
     * 例：ctrl+c,ctrl+v
     *
     * @param shortcutKeys
     */
    public static void execute(String shortcutKeys) {
        if (StrUtil.isBlank(shortcutKeys)) return;
        log.debug("执行快捷键：{}", shortcutKeys);
        String[] keys = shortcutKeys.split(",");
        for (int i = 0; i < keys.length; i++) {
            executor.executeShortcut(keys[i]);
            if (i < keys.length - 1) {
                try {
                    TimeUnit.MILLISECONDS.sleep(500);
                } catch (InterruptedException ignored) {
                }
            }
        }
    }

    public static void setClipboardString(String data) {
        // 获取系统剪切板
        Clipboard clipboard = Toolkit.getDefaultToolkit().getSystemClipboard();
        // 复制用户名到剪切板
        StringSelection selection1 = new StringSelection(data);
        clipboard.setContents(selection1, null);
    }

    /**
     * 读取剪切板文本，取不到时返回空串
     */
    public static String getClipboardString() {
        try {
            Clipboard clipboard = Toolkit.getDefaultToolkit().getSystemClipboard();
            Object data = clipboard.getData(DataFlavor.stringFlavor);
            return data == null ? "" : data.toString();
        } catch (Exception e) {
            log.debug("读取剪切板失败：{}", e.getMessage());
            return "";
        }
    }
}
