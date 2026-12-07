package cn.zhangheng.record.alert;

import cn.hutool.core.map.MapUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import cn.zhangheng.record.bean.Constant;
import cn.zhangheng.record.bean.Setting;
import cn.zhangheng.record.okhttp.OkHttpUtil;
import cn.zhangheng.record.util.MarkdownUtil;
import cn.zhangheng.record.util.ShortcutKeys;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.mail.Authenticator;
import javax.mail.Message;
import javax.mail.Multipart;
import javax.mail.PasswordAuthentication;
import javax.mail.Session;
import javax.mail.Transport;
import javax.mail.internet.InternetAddress;
import javax.mail.internet.MimeBodyPart;
import javax.mail.internet.MimeMessage;
import javax.mail.internet.MimeMultipart;
import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: 各告警渠道的具体发送实现。所有方法抛异常由 {@link AlertService} 统一收集成「渠道:结果」，
 * 单个渠道失败不影响其它渠道，也不会影响监听主流程。
 */
public final class AlertChannels {

    private AlertChannels() {
    }

    /**
     * 按当前配置算出要发的渠道：配了白名单就取白名单里且地址已填的，否则取所有已配置地址的渠道
     */
    public static List<AlertChannel> resolve(Setting setting) {
        Set<AlertChannel> channels = new LinkedHashSet<>();
        String whitelist = setting.getNoticeChannels();
        if (StrUtil.isNotBlank(whitelist)) {
            for (String name : whitelist.split("[,，;；]")) {
                AlertChannel channel = AlertChannel.parse(name);
                if (channel != null && channel.configured(setting)) {
                    channels.add(channel);
                }
            }
        } else {
            for (AlertChannel channel : AlertChannel.values()) {
                if (channel.configured(setting)) {
                    channels.add(channel);
                }
            }
        }
        return new ArrayList<>(channels);
    }

    /**
     * 逐个渠道发送，返回「渠道:成功 / 渠道:失败(原因)」列表
     */
    public static List<String> sendAll(Setting setting, AlertLevel level, String title, String content,
                                       List<AlertChannel> channels) {
        List<String> results = new ArrayList<>();
        for (AlertChannel channel : channels) {
            try {
                send(channel, setting, level, title, content);
                results.add(channel.getDisplay() + ":成功");
            } catch (Throwable e) {
                String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                if (reason.length() > 120) {
                    reason = reason.substring(0, 120) + "...";
                }
                results.add(channel.getDisplay() + ":失败(" + reason + ")");
            }
        }
        return results;
    }

    public static void send(AlertChannel channel, Setting setting, AlertLevel level,
                            String title, String content) throws Exception {
        switch (channel) {
            case XIZHI:
                sendXiZhi(setting, title, content);
                break;
            case WECOM:
                sendWeCom(setting, title, content);
                break;
            case DINGTALK:
                sendDingTalk(setting, title, content);
                break;
            case FEISHU:
                sendFeishu(setting, title, content);
                break;
            case WEBHOOK:
                sendWebhook(setting, level, title, content);
                break;
            case BARK:
                sendBark(setting, level, title, content);
                break;
            case MAIL:
                sendMail(setting, level, title, content);
                break;
            case WECHAT:
                if (!ShortcutKeys.wechatSendMsg(setting.getWeChatTarget(), title + "\n" + content,
                        setting.getWeChatSearchSkip())) {
                    throw new IllegalStateException("未进入目标联系人的会话，已取消发送");
                }
                break;
            default:
                throw new IllegalArgumentException("未知告警渠道：" + channel);
        }
    }

    // ------------------------------------------------------------------ 息知

    private static void sendXiZhi(Setting setting, String title, String content) throws Exception {
        HashMap<String, String> headers = MapUtil.of("User-Agent", Constant.User_Agent);
        String[] urls = setting.getXiZhiUrl().split(",");
        Exception last = null;
        int success = 0;
        for (String raw : urls) {
            String url = StrUtil.trimToNull(raw);
            if (url == null) {
                continue;
            }
            try {
                HashMap<String, String> param = new HashMap<>();
                param.put("title", title);
                param.put("content", content);
                String body = OkHttpUtil.postForm(url, param, headers);
                if (JSONUtil.isTypeJSON(body)) {
                    JSONObject object = JSONUtil.parseObj(body);
                    if (object.getInt("code", -1) != 200) {
                        throw new IllegalStateException(body);
                    }
                } else if (StrUtil.isBlank(body)) {
                    throw new IllegalStateException("响应为空");
                }
                success++;
            } catch (Exception e) {
                last = e;
            }
        }
        if (success == 0) {
            throw last != null ? last : new IllegalStateException("未配置有效的息知地址");
        }
    }

    // ------------------------------------------------------------------ 企业微信 / 钉钉 / 飞书

    private static void sendWeCom(Setting setting, String title, String content) throws Exception {
        JSONObject markdown = new JSONObject();
        markdown.set("content", "**" + title + "**\n" + content);
        JSONObject body = new JSONObject();
        body.set("msgtype", "markdown");
        body.set("markdown", markdown);
        postRobot(setting.getWecomWebhook(), body.toString());
    }

    private static void sendDingTalk(Setting setting, String title, String content) throws Exception {
        JSONObject markdown = new JSONObject();
        markdown.set("title", title);
        // 钉钉 markdown 需要空行才换行：先把连续空行压成一个，再统一换成双换行
        String normalized = content.replaceAll("\\n{2,}", "\n").replace("\n", "\n\n");
        markdown.set("text", "### " + title + "\n\n" + normalized);
        JSONObject body = new JSONObject();
        body.set("msgtype", "markdown");
        body.set("markdown", markdown);
        postRobot(signedDingTalkUrl(setting), body.toString());
    }

    private static void sendFeishu(Setting setting, String title, String content) throws Exception {
        JSONObject text = new JSONObject();
        text.set("text", title + "\n" + content);
        JSONObject body = new JSONObject();
        body.set("msg_type", "text");
        body.set("content", text);
        postRobot(setting.getFeishuWebhook(), body.toString());
    }

    /**
     * 机器人接口统一返回 {errcode/errCode, errmsg} 或 {code,msg}，非 0 视为失败
     */
    private static void postRobot(String url, String json) throws Exception {
        HashMap<String, String> headers = MapUtil.of("User-Agent", Constant.User_Agent);
        String body = OkHttpUtil.postJson(url, json, headers);
        if (StrUtil.isBlank(body)) {
            return;
        }
        if (JSONUtil.isTypeJSON(body)) {
            JSONObject obj = JSONUtil.parseObj(body);
            int errcode = obj.getInt("errcode", obj.getInt("errCode", obj.getInt("code", 0)));
            if (errcode != 0) {
                throw new IllegalStateException(obj.getStr("errmsg", obj.getStr("msg", body)));
            }
            // 飞书新接口用 code，成功是 0；老接口 StatusCode 为 0
            Integer statusCode = obj.getInt("StatusCode");
            if (statusCode != null && statusCode != 0) {
                throw new IllegalStateException(obj.getStr("StatusMessage", body));
            }
        }
    }

    private static String signedDingTalkUrl(Setting setting) throws Exception {
        String url = setting.getDingtalkWebhook();
        String secret = setting.getDingtalkSecret();
        if (StrUtil.isBlank(secret)) {
            return url;
        }
        long timestamp = System.currentTimeMillis();
        String stringToSign = timestamp + "\n" + secret;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] signData = mac.doFinal(stringToSign.getBytes(StandardCharsets.UTF_8));
        String sign = urlEncode(Base64.getEncoder().encodeToString(signData));
        return url + (url.contains("?") ? "&" : "?") + "timestamp=" + timestamp + "&sign=" + sign;
    }

    // ------------------------------------------------------------------ 通用 Webhook / Bark

    private static void sendWebhook(Setting setting, AlertLevel level, String title, String content) throws Exception {
        JSONObject body = new JSONObject();
        body.set("title", title);
        body.set("content", content);
        body.set("level", level.name());
        body.set("category", "直播监控");
        body.set("source", Constant.Application);
        body.set("ts", System.currentTimeMillis());
        HashMap<String, String> headers = MapUtil.of("User-Agent", Constant.User_Agent);
        if (StrUtil.isNotBlank(setting.getWebhookToken())) {
            headers.put("Authorization", "Bearer " + setting.getWebhookToken().trim());
        }
        String resp = OkHttpUtil.postJson(setting.getWebhookUrl(), body.toString(), headers);
        if (resp != null && resp.trim().startsWith("{") && resp.contains("\"code\"")) {
            int code = JSONUtil.parseObj(resp).getInt("code", 0);
            if (code != 0 && code != 200) {
                throw new IllegalStateException(resp);
            }
        }
    }

    private static void sendBark(Setting setting, AlertLevel level, String title, String content) throws Exception {
        String base = setting.getBarkUrl().trim();
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        JSONObject body = new JSONObject();
        body.set("title", title);
        body.set("body", content);
        body.set("group", "直播监控");
        // ERROR 用时效性通知，锁屏也能弹出来；WARN 用 active，不打断用户
        body.set("level", level == AlertLevel.ERROR ? "timeSensitive" : "active");
        HashMap<String, String> headers = MapUtil.of("User-Agent", Constant.User_Agent);
        OkHttpUtil.postJson(base, body.toString(), headers);
    }

    // ------------------------------------------------------------------ 邮件

    private static void sendMail(Setting setting, AlertLevel level, String title, String content) throws Exception {
        String host = setting.getMailHost();
        String username = StrUtil.blankToDefault(setting.getMailUsername(), "");
        String password = StrUtil.blankToDefault(setting.getMailPassword(), "");
        String from = StrUtil.blankToDefault(setting.getMailFrom(), username);
        if (StrUtil.isBlank(from)) {
            throw new IllegalStateException("未配置发件人");
        }
        Properties props = new Properties();
        props.put("mail.smtp.host", host);
        props.put("mail.smtp.port", String.valueOf(setting.getMailPort() <= 0 ? 465 : setting.getMailPort()));
        props.put("mail.smtp.auth", String.valueOf(StrUtil.isNotBlank(username)));
        props.put("mail.smtp.ssl.enable", String.valueOf(setting.isMailSsl()));
        props.put("mail.smtp.connectiontimeout", "10000");
        props.put("mail.smtp.timeout", "15000");
        props.put("mail.smtp.writetimeout", "15000");

        Session session = Session.getInstance(props, StrUtil.isBlank(username) ? null : new Authenticator() {
            @Override
            protected PasswordAuthentication getPasswordAuthentication() {
                return new PasswordAuthentication(username, password);
            }
        });
        MimeMessage message = new MimeMessage(session);
        message.setFrom(new InternetAddress(from));
        String[] tos = setting.getMailTo().split("[,，;；]");
        for (String to : tos) {
            if (StrUtil.isNotBlank(to)) {
                message.addRecipient(Message.RecipientType.TO, new InternetAddress(to.trim()));
            }
        }
        // AlertService 已给正式告警标题加过【提示】/【警告】等前缀，这里不能重复加；
        // 仅对没有级别前缀的测试邮件等标题补一次，避免出现“【提示】【提示】”。
        String subject = title == null ? "" : title.trim();
        if (!subject.startsWith("【")) {
            subject = "【" + level.getDisplay() + "】" + subject;
        }
        message.setSubject(subject, StandardCharsets.UTF_8.name());
        // 同时保留纯文本和 HTML 两段：客户端不支持 HTML 时仍能看到完整内容，
        // 支持 HTML 的客户端则能正常渲染 Markdown 的加粗、链接、列表和分隔线。
        MimeBodyPart textPart = new MimeBodyPart();
        textPart.setText(content, StandardCharsets.UTF_8.name());
        MimeBodyPart htmlPart = new MimeBodyPart();
        htmlPart.setContent(MarkdownUtil.toEmailHtml(content), "text/html; charset=UTF-8");
        Multipart multipart = new MimeMultipart("alternative");
        multipart.addBodyPart(textPart);
        multipart.addBodyPart(htmlPart);
        message.setContent(multipart);
        message.setSentDate(new Date());
        message.saveChanges();
        Transport.send(message);
    }

    private static String urlEncode(String value) throws UnsupportedEncodingException {
        return URLEncoder.encode(value, "UTF-8");
    }

    /**
     * 渠道配置概览，供 /alert/status 展示
     */
    public static Map<String, Object> describe(Setting setting) {
        Map<String, Object> map = new java.util.LinkedHashMap<>();
        for (AlertChannel channel : AlertChannel.values()) {
            map.put(channel.name().toLowerCase(), channel.configured(setting));
        }
        return map;
    }

    /**
     * 各渠道当前订阅的通知类型，供 /alert/status 展示
     */
    public static Map<String, Object> describeTypes(Setting setting) {
        Map<String, Object> map = new java.util.LinkedHashMap<>();
        for (AlertChannel channel : AlertChannel.values()) {
            List<String> types = new ArrayList<>();
            for (NoticeType type : channel.types(setting)) {
                types.add(type.name().toLowerCase());
            }
            map.put(channel.name().toLowerCase(), types);
        }
        return map;
    }
}

