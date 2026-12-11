package cn.zhangheng.kuaishou.util;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 快手在线人数展示值解析：740、1.2万、3.4w、1万+、1.2万人正在观看 等。
 * 只解析明确的“人”数，不用游戏分类热度。
 */
public final class KuaiShouCountUtil {
    /**
     * 抓第一个数字 + 可选倍率：兼容「1.2万」「1.2w」「1.2W」「3.4k」「1,234 人在看」
     * 这类页面文案，单位后面跟什么中文都不影响。
     */
    private static final Pattern COUNT_PATTERN =
            Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*(亿|万|w|W|k|K)?");

    private KuaiShouCountUtil() {
    }

    public static Integer parse(String text) {
        if (text == null) {
            return null;
        }
        String value = text.trim();
        if (value.isEmpty()) {
            return null;
        }
        // 去掉千分位与装饰符号，避免「1,234+」把数字拆断
        value = value.replace(",", "").replace("，", "").replace("+", "").trim();
        Matcher matcher = COUNT_PATTERN.matcher(value);
        if (!matcher.find()) {
            return null;
        }
        double number;
        try {
            number = Double.parseDouble(matcher.group(1));
        } catch (NumberFormatException e) {
            return null;
        }
        String unit = matcher.group(2);
        double multiplier = 1;
        if (unit != null) {
            switch (unit) {
                case "亿":
                    multiplier = 100_000_000;
                    break;
                case "万":
                case "w":
                case "W":
                    multiplier = 10_000;
                    break;
                case "k":
                case "K":
                    multiplier = 1_000;
                    break;
                default:
                    break;
            }
        }
        double result = number * multiplier;
        if (result > Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        return (int) Math.round(result);
    }
}