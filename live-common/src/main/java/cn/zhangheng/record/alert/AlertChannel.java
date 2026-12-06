package cn.zhangheng.record.alert;

import cn.zhangheng.record.bean.Setting;

import java.util.EnumSet;
import java.util.Set;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: 支持的告警渠道。是否真正发送由对应的配置项是否有值决定，
 * 这里只负责「渠道名」与「配置是否齐全」的判断，发送动作在 {@link AlertChannels}。
 */
public enum AlertChannel {

    XIZHI("息知"),
    WECOM("企业微信"),
    DINGTALK("钉钉"),
    FEISHU("飞书"),
    WEBHOOK("Webhook"),
    BARK("Bark"),
    MAIL("邮件"),
    WECHAT("微信客户端");

    private final String display;

    AlertChannel(String display) {
        this.display = display;
    }

    public String getDisplay() {
        return display;
    }

    /**
     * 该渠道在当前配置下是否可用
     */
    public boolean configured(Setting setting) {
        if (setting == null) {
            return false;
        }
        switch (this) {
            case XIZHI:
                return notBlank(setting.getXiZhiUrl());
            case WECOM:
                return notBlank(setting.getWecomWebhook());
            case DINGTALK:
                return notBlank(setting.getDingtalkWebhook());
            case FEISHU:
                return notBlank(setting.getFeishuWebhook());
            case WEBHOOK:
                return notBlank(setting.getWebhookUrl());
            case BARK:
                return notBlank(setting.getBarkUrl());
            case MAIL:
                return notBlank(setting.getMailHost()) && notBlank(setting.getMailTo());
            case WECHAT:
                return notBlank(setting.getWeChatTarget());
            default:
                return false;
        }
    }

    /**
     * 是否只承载直播开始/结束通知（未单独配置类型时的默认值）。
     * <p>
     * 息知地址、微信客户端对象是「房间通知」配置，默认只用来提醒开播/下播；
     * 需要时可以显式配置 notice.xiZhi.types / notice.weChat.types 覆盖。
     */
    public boolean livingOnly() {
        return this == XIZHI || this == WECHAT;
    }

    /**
     * 当前渠道订阅的通知类型。
     * <p>
     * 配置项为 notice.&lt;channel&gt;.types，支持 system、monitor、live 以及中文名；
     * 留空时使用默认值：息知/微信客户端只收 live，其余渠道三类全收。
     */
    public Set<NoticeType> types(Setting setting) {
        Set<NoticeType> configured = NoticeType.parseSet(typesConfig(setting));
        if (!configured.isEmpty()) {
            return configured;
        }
        return defaultTypes();
    }

    /**
     * 渠道类型配置项名称，便于文档和状态接口统一展示。
     */
    public String typesConfigKey() {
        if (this == XIZHI) {
            return "notice.xiZhi.types";
        }
        if (this == WECHAT) {
            return "notice.weChat.types";
        }
        return "notice." + name().toLowerCase() + ".types";
    }

    private Set<NoticeType> defaultTypes() {
        return livingOnly()
                ? EnumSet.of(NoticeType.LIVE)
                : EnumSet.allOf(NoticeType.class);
    }

    private String typesConfig(Setting setting) {
        if (setting == null) {
            return null;
        }
        switch (this) {
            case XIZHI:
                return setting.getXizhiNoticeTypes();
            case WECHAT:
                return setting.getWechatNoticeTypes();
            case WECOM:
                return setting.getWecomNoticeTypes();
            case DINGTALK:
                return setting.getDingtalkNoticeTypes();
            case FEISHU:
                return setting.getFeishuNoticeTypes();
            case WEBHOOK:
                return setting.getWebhookNoticeTypes();
            case BARK:
                return setting.getBarkNoticeTypes();
            case MAIL:
                return setting.getMailNoticeTypes();
            default:
                return null;
        }
    }

    /**
     * 解析配置里的渠道列表（逗号分隔，大小写不敏感）
     */
    public static AlertChannel parse(String name) {
        if (name == null) {
            return null;
        }
        for (AlertChannel channel : values()) {
            if (channel.name().equalsIgnoreCase(name.trim()) || channel.display.equals(name.trim())) {
                return channel;
            }
        }
        return null;
    }

    private static boolean notBlank(String value) {
        return value != null && !value.trim().isEmpty();
    }
}
