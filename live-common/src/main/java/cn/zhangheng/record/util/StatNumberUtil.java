package cn.zhangheng.record.util;

import cn.hutool.core.util.StrUtil;

import java.math.BigDecimal;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: 直播页统计值解析：把「1.2万」「3.4w」「1,234」「12.5亿」统一成数值。
 * 三个平台展示口径不一致，入库前必须归一，否则历史曲线没法比较。
 */
public final class StatNumberUtil {

    private StatNumberUtil() {
    }

    /**
     * @param raw 页面上取到的原始文本，允许带逗号、加号、单位后缀
     * @return 解析结果；无法解析（空值、纯符号「—」）返回 null，调用方按「平台未提供」处理
     */
    public static Long parse(String raw) {
        if (StrUtil.isBlank(raw)) {
            return null;
        }
        String text = raw.trim()
                .replace(",", "")
                .replace("，", "")
                .replace("+", "")
                .replace(" ", "");
        if (text.isEmpty()) {
            return null;
        }
        long multiplier = 1L;
        if (text.endsWith("亿")) {
            multiplier = 100_000_000L;
            text = text.substring(0, text.length() - 1);
        } else if (text.endsWith("万")) {
            multiplier = 10_000L;
            text = text.substring(0, text.length() - 1);
        } else if (text.endsWith("w") || text.endsWith("W")) {
            multiplier = 10_000L;
            text = text.substring(0, text.length() - 1);
        } else if (text.endsWith("k") || text.endsWith("K") || text.endsWith("千")) {
            multiplier = 1_000L;
            text = text.substring(0, text.length() - 1);
        }
        if (text.isEmpty()) {
            return null;
        }
        try {
            BigDecimal value = new BigDecimal(text);
            return value.multiply(BigDecimal.valueOf(multiplier)).longValue();
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 数值型字段的便捷包装（int/long/Integer 都能进来）
     */
    public static Long parse(Number value) {
        return value == null ? null : value.longValue();
    }
}
