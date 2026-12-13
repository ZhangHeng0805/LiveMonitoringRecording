package cn.zhangheng.record.subtitle;

import lombok.Setter;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/05/10 星期日 15:15
 * @version: 1.0
 * @description: 高性能弹幕字幕生成器（支持百万级日志，低内存占用）
 * 功能：同秒弹幕自动堆叠 + 流式处理 + 无内存溢出
 */
public abstract class SubtitleGenerator {
    protected static final DateTimeFormatter START_TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH-mm-ss");
    protected static final DateTimeFormatter LOG_TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    protected final int subtitleDurationSec;
    protected final String inputPath, outputPath, baseStartTime;
    @Setter
    private int delaySec = 3;
    /**
     * 截止时间（含）：分段录制时，一个视频只取它自己时间范围内的弹幕，
     * 不传（null）表示日志尾部全部计入。
     */
    @Setter
    private LocalDateTime endTime;
    /**
     * 日志和字幕统一使用 UTF-8，避免中文日志在 Windows 默认编码下乱码。
     */
    @Setter
    private Charset charset = StandardCharsets.UTF_8;

    protected SubtitleGenerator(int subtitleDurationSec, String inputPath, String outputPath, String baseStartTime) {
        this.subtitleDurationSec = subtitleDurationSec;
        this.inputPath = inputPath;
        this.outputPath = outputPath;
        this.baseStartTime = baseStartTime;
    }

    public void generate() throws IOException {
        LocalDateTime baseTime = LocalDateTime.parse(baseStartTime, START_TIME_FORMAT).minusSeconds(delaySec);//有延迟

        // 按【秒】分组存储弹幕，TreeMap自动排序
        TreeMap<Long, List<String>> secondGroupMap = new TreeMap<>();

        // 流式读取大文件，不会OOM
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(inputPath), charset));
             BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(outputPath), charset))) {

            String line;
            while ((line = br.readLine()) != null) {
                try {
                    // 1. 解析日志时间（只取前19位）
                    if (line.length() < 19) {
                        continue;
                    }
                    String timeStr = line.substring(0, 19);
                    LocalDateTime logTime = LocalDateTime.parse(timeStr, LOG_TIME_FORMAT);

                    if (logTime.isBefore(baseTime)) {
                        continue;
                    }
                    if (endTime != null && logTime.isAfter(endTime)) {
                        continue;
                    }

                    // 2. 计算相对于视频的秒数
                    long offsetSecond = ChronoUnit.SECONDS.between(baseTime, logTime);

                    // 3. 提取弹幕内容
                    int contentIndex = line.indexOf(" : ");
                    if (contentIndex == -1) continue;

                    String content = line.substring(contentIndex + 3).trim();
                    if (content.isEmpty()) continue;

                    // 4. 按秒分组（同秒弹幕放一起）
                    secondGroupMap.computeIfAbsent(offsetSecond, k -> new ArrayList<>()).add(content);

                } catch (Exception ignored) {
                    // 解析失败直接跳过，不影响整体
                }
            }
            writeSubtitle(secondGroupMap, bw);
        }
    }

    protected abstract void writeSubtitle(TreeMap<Long, List<String>> secondGroupMap, BufferedWriter bw) throws IOException;

    protected String formatMsToSrt(long millis, String format) {
        long hours = millis / 3600000;
        long minutes = (millis % 3600000) / 60000;
        long seconds = (millis % 60000) / 1000;
        long ms = millis % 1000;
        return String.format(format, hours, minutes, seconds, ms);
    }
}
