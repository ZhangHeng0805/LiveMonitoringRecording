package cn.zhangheng.record.subtitle;

import cn.hutool.core.util.StrUtil;
import com.zhangheng.file.FileUtil;
import lombok.Setter;

import java.io.BufferedWriter;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/05/10 星期日 22:04
 * @version: 1.0
 * @description: 顶部飘动 ASS 弹幕生成器，抖音 / B 站共用
 */
public class AssGenerator extends SubtitleGenerator {
    private static final int CHAIN_GAP_PX = 24;
    /**
     * 合并标记：只在生成阶段使用，最终会替换成 ASS 颜色标签，不会出现在字幕文本里。
     */
    private static final String MERGED_COUNT_START = "\u0001";
    private static final String MERGED_COUNT_END = "\u0002";
    private static final String MERGED_COUNT_COLOR = "{\\c&H00FFFF&}";
    private static final String PRIMARY_COLOR_RESET = "{\\c&H50FFFFFF&}";
    private int x = 1080, y = 1920, fontSize = 48;

    /**
     * 希望最后一条弹幕相对原始时间最多延迟多少秒。
     */
    @Setter
    private int maxDelaySec = 5;

    /**
     * 高密度时单条弹幕最低保留时长，避免为了压延迟把弹幕快成残影。
     */
    @Setter
    private int minDurationMs = 2000;

    public AssGenerator(int subtitleDurationSec, String inputPath) {
        super(subtitleDurationSec, inputPath,
                inputPath.substring(0, inputPath.lastIndexOf(".")) + ".ass",
                FileUtil.getName(inputPath).substring(0, 19)
        );
    }

    public AssGenerator(int subtitleDurationSec, String inputPath, String baseStartTime) {
        super(subtitleDurationSec, inputPath,
                inputPath.substring(0, inputPath.lastIndexOf(".")) + ".ass",
                baseStartTime
        );
    }

    /**
     * 指定输出路径与基准时间：分段录制时用来给每个视频单独出一份字幕，
     * 基准时间取该视频的开始时间，字幕内的偏移量就与视频画面对齐。
     */
    public AssGenerator(int subtitleDurationSec, String inputPath, String outputPath, String baseStartTime) {
        super(subtitleDurationSec, inputPath, outputPath, baseStartTime);
    }

    public void setXY(int x, int y) {
        this.x = x;
        this.y = y;
        if (x > y) {
            fontSize = 30;
        } else {
            fontSize = 48;
        }
    }

    private String formatMsToSrt(long millis) {
        return super.formatMsToSrt(millis, "%02d:%02d:%02d.%03d");
    }

    @Override
    protected void writeSubtitle(TreeMap<Long, List<String>> secondGroupMap, BufferedWriter bw) throws IOException {
        bw.write(getHeader());
        bw.newLine();
        int i = 0;
        int[] indexes = {0, 2, 4, 1, 3, 5};
        // 整份字幕统一一个 Banner delay，保证所有弹幕滚速一致。
        // 如果后一条比前一条快，就会从后面追上去，光算“尾部离开入口”是挡不住的。
        int maxDensity = 0;
        for (List<String> list : secondGroupMap.values()) {
            int size = list.size();
            if (size > indexes.length) {
                size = new HashSet<>(list).size();
            }
            maxDensity = Math.max(maxDensity, size);
        }
        int bannerDelay = maxDensity > indexes.length
                ? Math.max(1, Math.min(10, 10 * indexes.length / maxDensity))
                : 10;
        // 每条轨道下一次可以接下一条弹幕的时间（毫秒）。不是等上一条完全结束，而是等它尾部离开右侧入口。
        long[] laneFreeAt = new long[indexes.length];
        for (Long offsetSecond : secondGroupMap.keySet()) {
            List<String> contents = secondGroupMap.get(offsetSecond);
            // 同一秒超过 6 条时先合并完全相同的弹幕，避免重复内容占满轨道造成无意义延迟。
            // 合并后保留出现次数，例如“666 ×8”，不丢消息。
            if (contents.size() > indexes.length) {
                contents = mergeSameSecondDuplicates(contents);
            }
            long desiredStartMs = offsetSecond * 1000;
            // 同一秒弹幕超过 6 条时，按密度缩短单条持续时间；弹幕越多，滚动越快，轨道释放越早。
            int density = contents.size();
            for (String content : contents) {
                int textLength = content.length();
                int add;
                if (textLength < 10) {
                    add = 5;
                } else if (textLength < 20) {
                    add = 10;
                } else if (textLength < 30) {
                    add = 15;
                } else {
                    add = 20;
                }
                long durationMs = (long) (subtitleDurationSec + add) * 1000;
                if (density > indexes.length) {
                    // 弹幕多时再按密度缩短事件持续时间，最低保留 4 秒；
                    // 再按“6 条轨道需要几波”压一次，让最后一条尽量落在 maxDelaySec 内。
                    durationMs = Math.max(4000L, durationMs * indexes.length / density);
                    int waves = (density + indexes.length - 1) / indexes.length;
                    long durationCapMs = maxDelaySec * 1000L / Math.max(1, waves - 1);
                    durationMs = Math.min(durationMs, Math.max(minDurationMs, durationCapMs));
                }
                // Banner 的 duration 只决定文字什么时候消失，不决定滚动速度；
                // 至少保留到文字完整滚出屏幕，避免弹幕在半路突然消失。
                int textWidth = estimateTextWidth(content);
                long fullScrollMs = ((long) x + textWidth) * bannerDelay;
                durationMs = Math.max(durationMs, fullScrollMs);
                long startMs = desiredStartMs;
                int preferredLane = i % indexes.length;
                int lane = -1;
                // 优先使用本轮轮转到的轨道；该轨道忙时再找同秒内其他空闲轨道。
                for (int offset = 0; offset < indexes.length; offset++) {
                    int candidate = (preferredLane + offset) % indexes.length;
                    if (laneFreeAt[candidate] <= desiredStartMs) {
                        lane = candidate;
                        break;
                    }
                }
                // 6 条轨道都忙：排到最早空闲的轨道，弹幕整体延后，不覆盖正在显示的弹幕。
                if (lane == -1) {
                    lane = 0;
                    for (int j = 1; j < laneFreeAt.length; j++) {
                        if (laneFreeAt[j] < laneFreeAt[lane]) {
                            lane = j;
                        }
                    }
                    startMs = laneFreeAt[lane];
                }
                long endMs = startMs + durationMs;
                // 下一条可以接在这条的尾部之后，不必等整条滚完；但必须等尾部离开右侧入口。
                long tailClearMs = calculateTailClearMs(content, durationMs, bannerDelay);
                laneFreeAt[lane] = startMs + tailClearMs;
                String format = StrUtil.format("Dialogue: {},{},{},TopDanmu{},,0,0,0,Banner;{};0;0,{}",
                        i + 1,
                        formatMsToSrt(startMs),
                        formatMsToSrt(endMs),
                        indexes[lane],
                        bannerDelay,
                        escapeAssText(content)
                );
                bw.write(format);
                bw.newLine();
                i++;
            }
        }
    }

    /**
     * 计算“上一条尾部离开右侧入口”需要的时间。
     * Banner 的 delay 是滚动速度：大约每 delay 毫秒移动 1 个 PlayRes 像素，
     * 所以尾部清空时间 = 文本宽度 + 间距 乘以 delay，和事件持续时间无关。
     * 如果事件先结束，文字已经消失，轨道最晚在 endMs 就可用。
     */
    private long calculateTailClearMs(String content, long durationMs, int bannerDelay) {
        int textWidth = estimateTextWidth(content);
        long clearMs = (long) (textWidth + CHAIN_GAP_PX) * bannerDelay;
        return Math.max(200L, Math.min(durationMs, clearMs));
    }

    /**
     * 粗略估算 Banner 单行文本宽度：中文按一个字号宽，英文/数字按半个字号宽。
     */
    private int estimateTextWidth(String content) {
        content = content.replace(MERGED_COUNT_START, "").replace(MERGED_COUNT_END, "");
        int width = 0;
        for (int i = 0; i < content.length(); i++) {
            char c = content.charAt(i);
            if (Character.isWhitespace(c)) {
                width += fontSize / 4;
            } else if (c < 0x2E80) {
                width += fontSize / 2;
            } else {
                width += fontSize;
            }
        }
        return Math.max(fontSize, width);
    }

    /**
     * 合并同一秒内完全相同的弹幕，并附加出现次数。
     * 只在同一秒内合并，不跨秒合并，避免丢失弹幕发生的时间信息。
     */
    private List<String> mergeSameSecondDuplicates(List<String> contents) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String content : contents) {
            counts.merge(content, 1, Integer::sum);
        }
        if (counts.size() == contents.size()) {
            return contents;
        }
        List<String> merged = new ArrayList<>(counts.size());
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            int count = entry.getValue();
            merged.add(count > 1
                    ? entry.getKey() + MERGED_COUNT_START + " ×" + count + MERGED_COUNT_END
                    : entry.getKey());
        }
        return merged;
    }

    /**
     * ASS 文本中的花括号会被当成标签，换行需要转成 \N。
     */
    private String escapeAssText(String content) {
        return content.replace("{", "\\{")
                .replace("}", "\\}")
                .replace("\r", "")
                .replace("\n", "\\N")
                .replace(MERGED_COUNT_START, MERGED_COUNT_COLOR)
                .replace(MERGED_COUNT_END, PRIMARY_COLOR_RESET);
    }

    private String getHeader() {
        return "[Script Info]\n" +
                "Title: 顶部飘动弹幕\n" +
                "ScriptType: v4.00+\n" +
                "PlayResX: " + x + "\n" +
                "PlayResY: " + y + "\n" +
                "Timer: 100.00\n" +
                "\n" +
                "[V4+ Styles]\n" +
                "Format: Name,Fontname,Fontsize,PrimaryColour,SecondaryColour,OutlineColour,BackColour,Bold,Italic,Underline,StrikeOut,ScaleX,ScaleY,Spacing,Angle,BorderStyle,Outline,Shadow,Alignment,MarginL,MarginR,MarginV,Encoding\n" +
                "Style: TopDanmu0,微软雅黑," + fontSize + ",&H50FFFFFF,&H00000000,&H60000000,&H00000000,1,0,0,0,100,100,0,0,0,1,0,7,0,0,50,1\n" +
                "Style: TopDanmu1,微软雅黑," + fontSize + ",&H50FFFFFF,&H00000000,&H60000000,&H00000000,1,0,0,0,100,100,0,0,0,1,0,7,0,0,100,1\n" +
                "Style: TopDanmu2,微软雅黑," + fontSize + ",&H50FFFFFF,&H00000000,&H60000000,&H00000000,1,0,0,0,100,100,0,0,0,1,0,7,0,0,150,1\n" +
                "Style: TopDanmu3,微软雅黑," + fontSize + ",&H50FFFFFF,&H00000000,&H60000000,&H00000000,1,0,0,0,100,100,0,0,0,1,0,7,0,0,200,1\n" +
                "Style: TopDanmu4,微软雅黑," + fontSize + ",&H50FFFFFF,&H00000000,&H60000000,&H00000000,1,0,0,0,100,100,0,0,0,1,0,7,0,0,250,1\n" +
                "Style: TopDanmu5,微软雅黑," + fontSize + ",&H50FFFFFF,&H00000000,&H60000000,&H00000000,1,0,0,0,100,100,0,0,0,1,0,7,0,0,300,1\n" +
                "\n" +
                "[Events]\n" +
                "Format: Layer,Start,End,Style,Name,MarginL,MarginR,MarginV,Effect,Text";
    }
}
