package cn.zhangheng.record.subtitle;

import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/12/13 星期日
 * @version: 1.0
 * @description: 按视频切片生成字幕
 * <p>
 * 一场直播可能被断流/画质切换/15G 分段切成多个视频，而弹幕日志只有一份。
 * 这里用「视频文件名里的开始时间 + 该段时长」从同一份聊天日志里截出属于这个视频的那一段，
 * 输出与视频同名的 .ass（放在视频旁边），这样每个视频都有自己的字幕，且时间轴对得上。
 */
@Slf4j
public final class VideoSubtitleWriter {

    /** 录制文件命名里的开始时间：…直播录制2026-12-13 00-00-43[标题].flv */
    private static final DateTimeFormatter NAME_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH-mm-ss");
    private static final Pattern TIME_IN_NAME =
            Pattern.compile("(\\d{4}-\\d{2}-\\d{2} \\d{2}-\\d{2}-\\d{2})");
    /** 与场次级字幕保持一致的单条弹幕时长 */
    private static final int SUBTITLE_DURATION_SEC = 10;

    private VideoSubtitleWriter() {
    }

    /**
     * 为一个视频生成同名字幕
     *
     * @param chatLog    本场弹幕聊天日志
     * @param media      视频文件（flv / mp4 均可）
     * @param durationMs 该段时长，未知传 <=0（不设上界，日志尾部全部计入）
     * @return 生成的字幕文件；无法生成（日志缺失、文件名没有时间）返回 null
     */
    public static File write(Path chatLog, Path media, long durationMs) {
        if (chatLog == null || media == null) {
            return null;
        }
        if (!Files.isRegularFile(chatLog) || !Files.isRegularFile(media)) {
            return null;
        }
        LocalDateTime start = parseStartTime(media.getFileName().toString());
        if (start == null) {
            log.debug("视频文件名里没有开始时间，跳过分段字幕：{}", media);
            return null;
        }
        LocalDateTime end = durationMs > 0 ? start.plusNanos(durationMs * 1_000_000L) : null;
        Path output = subtitlePathOf(media);
        try {
            AssGenerator generator = new AssGenerator(SUBTITLE_DURATION_SEC,
                    chatLog.toString(), output.toString(), start.format(NAME_TIME));
            generator.setEndTime(end);
            generator.generate();
            return output.toFile();
        } catch (IOException e) {
            log.warn("分段字幕生成失败：{}，{}", media, e.getMessage());
            return null;
        }
    }

    /** 字幕路径：与视频同目录同名，只把扩展名换成 .ass */
    public static Path subtitlePathOf(Path media) {
        String name = media.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        Path parent = media.getParent();
        return parent == null ? media.getFileSystem().getPath(base + ".ass") : parent.resolve(base + ".ass");
    }

    /** 从录制文件名里取出开始时间 */
    public static LocalDateTime parseStartTime(String fileName) {
        if (fileName == null) {
            return null;
        }
        Matcher m = TIME_IN_NAME.matcher(fileName);
        if (!m.find()) {
            return null;
        }
        try {
            return LocalDateTime.parse(m.group(1), NAME_TIME);
        } catch (Exception e) {
            return null;
        }
    }
}
