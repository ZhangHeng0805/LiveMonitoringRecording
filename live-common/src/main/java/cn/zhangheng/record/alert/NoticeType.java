package cn.zhangheng.record.alert;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * 通知类型：渠道可以按类型订阅，避免把开播提醒、监听运维和系统告警混在一起。
 *
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 */
public enum NoticeType {

    /** 系统通知：磁盘不足、渠道连通性测试等宿主/程序级信息 */
    SYSTEM("系统通知"),
    /** 监听通知：手动停止、监听异常退出、录制健康异常 */
    MONITOR("监听通知"),
    /** 直播通知：开播、下播 */
    LIVE("直播通知");

    private final String display;

    NoticeType(String display) {
        this.display = display;
    }

    public String getDisplay() {
        return display;
    }

    /**
     * 解析配置值，支持英文名、中文全称和常用简称。
     */
    public static NoticeType parse(String value) {
        if (value == null) {
            return null;
        }
        String text = value.trim();
        if (text.isEmpty()) {
            return null;
        }
        for (NoticeType type : values()) {
            if (type.name().equalsIgnoreCase(text) || type.display.equals(text)) {
                return type;
            }
        }
        switch (text) {
            case "系统":
                return SYSTEM;
            case "监听":
                return MONITOR;
            case "直播":
            case "直播事件":
                return LIVE;
            case "监听事件":
            case "录制健康":
                return MONITOR;
            default:
                return null;
        }
    }

    /**
     * 解析逗号/分号/空白分隔的类型列表，非法项直接忽略。
     */
    public static Set<NoticeType> parseSet(String value) {
        if (value == null || value.trim().isEmpty()) {
            return Collections.emptySet();
        }
        EnumSet<NoticeType> types = EnumSet.noneOf(NoticeType.class);
        for (String item : value.split("[,，;；\\s]+")) {
            NoticeType type = parse(item);
            if (type != null) {
                types.add(type);
            }
        }
        return types;
    }

    /**
     * 把历史分类兼容到三类；磁盘告警归系统，其余录制健康归监听。
     */
    public static NoticeType fromCategory(String category, String code) {
        if (category == null) {
            return SYSTEM;
        }
        String text = category.trim();
        if ("录制健康".equals(text)) {
            return code != null && code.startsWith("disk-") ? SYSTEM : MONITOR;
        }
        NoticeType type = parse(text);
        return type == null ? SYSTEM : type;
    }

    /**
     * 旧分类名兼容：直播事件 → 直播通知，监听事件 → 监听通知，系统 → 系统通知。
     */
    public static String normalizeCategory(String category, String code) {
        return fromCategory(category, code).getDisplay();
    }
}
