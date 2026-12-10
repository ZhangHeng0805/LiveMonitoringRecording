package cn.zhangheng.tool.extractor;

import cn.zhangheng.tool.bean.FrameCandidate;
import cn.zhangheng.tool.config.FrameExtractConfig;
import cn.zhangheng.tool.util.PixelMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 选帧策略：从一堆候选画面里挑出"不重复、覆盖全片、单帧最优"的若干张。
 * <p>
 * 四步，前一步没填满才走下一步：
 * <ol>
 *     <li><b>分桶覆盖</b>（约 70% 名额）：把时间轴均分成若干桶，每桶选一张最优。
 *         只按总分排序取前 N 会出现"精彩片段挨着出十张、其余半小时一张没有"，分桶能保证全片都有代表帧；</li>
 *     <li><b>镜头保底</b>：按直方图差异切镜头，还没被代表的镜头各补一张，跨场景不漏；</li>
 *     <li><b>分数补足</b>：剩余名额按综合分数从高到低补；</li>
 *     <li><b>兜底</b>：任何约束都不满足时至少返回分数最高的一张，绝不输出空结果。</li>
 * </ol>
 * 全过程都受"最小时间间隔 + dHash 汉明距离"约束，避免同一画面重复输出。
 *
 * @author: ZhangHeng
 * @version: 2.0
 */
public final class FrameSelector {

    private static final Logger LOG = LoggerFactory.getLogger(FrameSelector.class);

    /** 分桶覆盖占用的名额比例 */
    private static final double BUCKET_RATIO = 0.7;

    private FrameSelector() {
    }

    public static List<FrameCandidate> select(List<FrameCandidate> candidates, FrameExtractConfig config) {
        List<FrameCandidate> selected = new ArrayList<>();
        if (candidates == null || candidates.isEmpty()) {
            return selected;
        }

        // 先切镜头（用全部候选，包括被判废的，时间轴才连续）
        int shot = 0;
        for (int i = 0; i < candidates.size(); i++) {
            FrameCandidate c = candidates.get(i);
            if (i > 0 && c.getMetrics().getSceneDiff() > config.getShotThreshold()) {
                shot++;
            }
            c.setShotIndex(shot);
        }

        List<FrameCandidate> valid = new ArrayList<>();
        for (FrameCandidate c : candidates) {
            if (c.getMetrics().getRejectReason() == null) {
                valid.add(c);
            }
        }
        if (valid.isEmpty()) {
            // 全片没有一帧过硬门槛（极暗/极模糊的录制），退回按分数取前 N，保证有输出
            valid = new ArrayList<>(candidates);
        }

        int maxFrames = Math.max(1, config.getMaxFrames());
        Set<Integer> usedIdx = new HashSet<>();

        // 1. 分桶覆盖：每桶内按分数排序，取第一个满足"不重样"约束的
        int bucketSlots = Math.max(1, (int) Math.round(maxFrames * BUCKET_RATIO));
        long firstMs = candidates.get(0).getTimeMs();
        long lastMs = candidates.get(candidates.size() - 1).getTimeMs();
        long span = Math.max(1, lastMs - firstMs);
        Map<Integer, List<FrameCandidate>> buckets = new LinkedHashMap<>();
        for (FrameCandidate c : valid) {
            int bucket = (int) Math.min(bucketSlots - 1, (c.getTimeMs() - firstMs) * bucketSlots / span);
            buckets.computeIfAbsent(bucket, k -> new ArrayList<>()).add(c);
        }
        int bucketPicks = 0;
        for (List<FrameCandidate> bucket : buckets.values()) {
            if (selected.size() >= maxFrames) {
                break;
            }
            bucket.sort(Comparator.comparingDouble((FrameCandidate c) -> c.getMetrics().getScore()).reversed());
            for (FrameCandidate c : bucket) {
                if (acceptable(c, selected, config, true)) {
                    selected.add(c);
                    usedIdx.add(c.getIndex());
                    bucketPicks++;
                    break;
                }
            }
        }

        // 2. 镜头保底：还没被代表的镜头各补一张
        Map<Integer, List<FrameCandidate>> byShot = new LinkedHashMap<>();
        for (FrameCandidate c : valid) {
            byShot.computeIfAbsent(c.getShotIndex(), k -> new ArrayList<>()).add(c);
        }
        Set<Integer> coveredShots = new HashSet<>();
        for (FrameCandidate c : selected) {
            coveredShots.add(c.getShotIndex());
        }
        for (Map.Entry<Integer, List<FrameCandidate>> entry : byShot.entrySet()) {
            if (selected.size() >= maxFrames) {
                break;
            }
            if (coveredShots.contains(entry.getKey())) {
                continue;
            }
            FrameCandidate best = bestOfShot(entry.getValue());
            if (best != null && usedIdx.add(best.getIndex()) && acceptable(best, selected, config, true)) {
                selected.add(best);
            }
        }

        // 3. 分数补足，先严格（时间间隔 + 相似度），再放宽相似度
        List<FrameCandidate> byScore = new ArrayList<>(valid);
        byScore.sort(Comparator.comparingDouble((FrameCandidate c) -> c.getMetrics().getScore()).reversed());
        for (boolean checkHash : new boolean[]{true, false}) {
            for (FrameCandidate c : byScore) {
                if (selected.size() >= maxFrames) {
                    break;
                }
                if (usedIdx.contains(c.getIndex())) {
                    continue;
                }
                if (acceptable(c, selected, config, checkHash)) {
                    selected.add(c);
                    usedIdx.add(c.getIndex());
                }
            }
        }

        // 4. 兜底
        if (selected.isEmpty()) {
            selected.add(byScore.get(0));
        }

        selected.sort(Comparator.comparingLong(FrameCandidate::getTimeMs));
        LOG.info("选帧: 候选 {} / 有效 {}，分桶 {} 段取 {}，最终 {} 张（{} ~ {}）",
                candidates.size(), valid.size(), buckets.size(), bucketPicks, selected.size(),
                selected.get(0).timeLabel(), selected.get(selected.size() - 1).timeLabel());
        return selected;
    }

    /**
     * 镜头内挑最优：镜头前 2 帧经常是转场残影/淡入，帧数够时跳过。
     */
    private static FrameCandidate bestOfShot(List<FrameCandidate> shotFrames) {
        if (shotFrames.isEmpty()) {
            return null;
        }
        int start = shotFrames.size() >= 3 ? 1 : 0;
        FrameCandidate best = null;
        for (int i = start; i < shotFrames.size(); i++) {
            FrameCandidate c = shotFrames.get(i);
            if (best == null || c.getMetrics().getScore() > best.getMetrics().getScore()) {
                best = c;
            }
        }
        return best;
    }

    private static boolean acceptable(FrameCandidate c, List<FrameCandidate> selected,
                                      FrameExtractConfig config, boolean checkHash) {
        for (FrameCandidate s : selected) {
            if (Math.abs(s.getTimeMs() - c.getTimeMs()) < config.getMinIntervalSeconds() * 1000) {
                return false;
            }
            if (checkHash && PixelMetrics.hamming(s.getHash(), c.getHash()) <= config.getHashDistance()) {
                return false;
            }
        }
        return true;
    }
}
