package cn.zhangheng.kuaishou.util;

import cn.hutool.core.util.StrUtil;

/**
 * 快手在线人数展示值解析：740、1.2万、3.4w、1万+ 等。
 * 只解析明确的“人”数，不用游戏分类热度。
 */
public final class KuaiShouCountUtil {
    private KuaiShouCountUtil() {
    }

    public static Integer parse(String text) {
        if (StrUtil.isBlank(text)) {
            return null;
        }
        String value = text.trim()
                .replace(",", "")
                .replace("+", "")
                .replace("人在看", "")
                .replace("在线观众", "")
                .trim();
        if (value.isEmpty()) {
            return null;
        }
        double multiplier = 1;
        if (value.endsWith("万") || value.endsWith("w") || value.endsWith("W")) {
            multiplier = 10_000;
            value = value.substring(0, value.length() - 1);
        } else if (value.endsWith("亿")) {
            multiplier = 100_000_000;
            value = value.substring(0, value.length() - 1);
        }
        try {
            double number = Double.parseDouble(value);
            return (int) Math.round(number * multiplier);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
