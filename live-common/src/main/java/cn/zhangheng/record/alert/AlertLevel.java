package cn.zhangheng.record.alert;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: 告警级别。级别只影响「推不推」和展示样式，不影响本地日志（本地一律写全）
 */
public enum AlertLevel {

    INFO("提示"),
    WARN("警告"),
    ERROR("严重");

    private final String display;

    AlertLevel(String display) {
        this.display = display;
    }

    public String getDisplay() {
        return display;
    }

    /**
     * 解析配置里的级别，非法值按 WARN 处理（宁可多推，也不要因为写错一个字把告警全关掉）
     */
    public static AlertLevel parse(String value) {
        if (value == null) {
            return WARN;
        }
        for (AlertLevel level : values()) {
            if (level.name().equalsIgnoreCase(value.trim())) {
                return level;
            }
        }
        return WARN;
    }

    public boolean atLeast(AlertLevel other) {
        return other == null || this.ordinal() >= other.ordinal();
    }
}
