package cn.zhangheng.record.http_server.util;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import cn.zhangheng.common.cron.CronTask;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * IP 黑名单：被拉黑的来源无法获取令牌。
 * <p>
 * 规则支持三种写法，够覆盖常见场景：
 * <ul>
 *   <li>精确 IP：{@code 1.2.3.4}</li>
 *   <li>通配：{@code 192.168.1.*}、{@code 2001:db8:*}</li>
 *   <li>IPv4 网段：{@code 10.0.0.0/8}</li>
 * </ul>
 * 回环地址（127.0.0.1、::1）永远不会被拦截，避免在面板上把自己锁在门外；
 * 记录可设时长，到点自动失效，状态落在程序目录的 {@code ip-blacklist.json}。
 *
 * @author: ZhangHeng
 */
@Slf4j
public final class IpBlacklist {

    /** 黑名单文件（程序工作目录） */
    private static final String FILE_NAME = "ip-blacklist.json";
    /** 定期清理表达式：每 5 分钟整（Quartz 风格：秒 分 时 日 月 周） */
    private static final String CLEANUP_CRON = "0 0/5 * * * ?";
    /** 最多记录的规则条数，防止被刷接口灌爆 */
    private static final int MAX_ENTRIES = 500;

    private static final Map<String, Entry> ENTRIES = new ConcurrentHashMap<>();
    /** 定期清理任务（持有引用，避免被回收） */
    private static volatile CronTask cleanupTask;
    /** 按需启停清理任务的互斥锁：防止并发拉黑同时拉起两个任务 */
    private static final Object CLEANUP_LOCK = new Object();

    static {
        load();
        // 只有从文件里恢复了规则才需要清理；否则等第一次拉黑再懒启动
        if (!ENTRIES.isEmpty()) {
            ensureCleanupTask();
        }
    }

    private IpBlacklist() {
    }

    /**
     * 判断来源是否被拉黑。回环地址一律放行，保证本地始终能进管理面板。
     * <p>这是每个请求都会走的热点，只做内存匹配；过期规则由 {@link #cleanupTask} 定时清掉。
     */
    public static boolean isBlocked(String ip) {
        if (StrUtil.isBlank(ip)) {
            return false;
        }
        if (ENTRIES.isEmpty()) {
            return false;
        }
        String target = normalize(ip);
        if (isLoopback(target)) {
            return false;
        }
        long now = System.currentTimeMillis();
        for (Entry entry : ENTRIES.values()) {
            if (entry.expireAt > 0 && entry.expireAt <= now) {
                continue;
            }
            if (matches(entry.rule, target)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 新增（或覆盖）一条黑名单规则
     *
     * @param rule     IP / 通配 / CIDR
     * @param reason   备注原因
     * @param minutes  有效时长（分钟），0 或不传表示永久
     * @param addedBy  操作来源 IP
     * @return 空串表示成功，否则是失败原因
     */
    public static synchronized String add(String rule, String reason, long minutes, String addedBy) {
        String normalized = normalizeRule(rule);
        if (StrUtil.isBlank(normalized)) {
            return "IP 或网段不能为空";
        }
        if (!isValidRule(normalized)) {
            return "规则格式不支持：" + normalized + "（可用 1.2.3.4 / 192.168.1.* / 10.0.0.0/8）";
        }
        if (isLoopback(normalized) || "127.0.0.0/8".equals(normalized)) {
            return "回环地址不能拉黑，否则本地管理会进不来";
        }
        if (ENTRIES.size() >= MAX_ENTRIES && !ENTRIES.containsKey(normalized)) {
            return "黑名单已达上限 " + MAX_ENTRIES + " 条，请先清理";
        }
        long now = System.currentTimeMillis();
        long expireAt = minutes > 0 ? now + minutes * 60_000L : 0L;
        ENTRIES.put(normalized, new Entry(normalized, StrUtil.nullToEmpty(reason), now, expireAt,
                StrUtil.nullToEmpty(addedBy)));
        save();
        // 有规则了才需要到期清理
        ensureCleanupTask();
        log.warn("已拉黑 IP 规则 {}（{}），操作来源 {}",
                normalized, expireAt > 0 ? "到期 " + expireAt : "永久", addedBy);
        return "";
    }

    /**
     * 移除规则
     *
     * @return 是否确实删掉了一条
     */
    public static synchronized boolean remove(String rule) {
        String normalized = normalizeRule(rule);
        if (StrUtil.isBlank(normalized)) {
            return false;
        }
        boolean removed = ENTRIES.remove(normalized) != null;
        if (removed) {
            save();
            if (ENTRIES.isEmpty()) {
                // 解除了最后一条，清理任务没有存在意义
                stopCleanupTask("黑名单已空");
            }
            log.warn("已解除 IP 黑名单规则 {}", normalized);
        }
        return removed;
    }

    /**
     * 黑名单列表（未过期的在前，新加的在前）
     */
    public static List<Map<String, Object>> list() {
        cleanupExpired();
        long now = System.currentTimeMillis();
        List<Entry> all = new ArrayList<>(ENTRIES.values());
        all.sort(Comparator
                .comparingInt((Entry e) -> e.expireAt > 0 && e.expireAt <= now ? 1 : 0)
                .thenComparing(Comparator.comparingLong((Entry e) -> e.createdAt).reversed()));
        List<Map<String, Object>> out = new ArrayList<>(all.size());
        for (Entry e : all) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("rule", e.rule);
            row.put("reason", e.reason);
            row.put("createdAt", e.createdAt);
            row.put("expireAt", e.expireAt);
            row.put("addedBy", e.addedBy);
            row.put("permanent", e.expireAt <= 0);
            row.put("expired", e.expireAt > 0 && e.expireAt <= now);
            row.put("leftSec", e.expireAt <= 0 ? -1L : Math.max(0L, (e.expireAt - now) / 1000));
            out.add(row);
        }
        return out;
    }

    /**
     * 黑名单概况
     */
    public static Map<String, Object> stats() {
        cleanupExpired();
        long now = System.currentTimeMillis();
        long active = ENTRIES.values().stream().filter(e -> e.expireAt <= 0 || e.expireAt > now).count();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", active);
        out.put("total", ENTRIES.size());
        out.put("max", MAX_ENTRIES);
        out.put("blacklistFile", new File(FILE_NAME).getAbsolutePath());
        out.put("persisted", new File(FILE_NAME).exists());
        return out;
    }

    // ---------------------------------------------------------------- 匹配

    private static boolean matches(String rule, String ip) {
        if (rule.equals(ip)) {
            return true;
        }
        if (rule.indexOf('/') > 0) {
            return matchCidr(rule, ip);
        }
        if (rule.indexOf('*') >= 0) {
            return wildcardPattern(rule).matcher(ip).matches();
        }
        return false;
    }

    private static Pattern wildcardPattern(String rule) {
        StringBuilder regex = new StringBuilder("^");
        for (char c : rule.toCharArray()) {
            if (c == '*') {
                regex.append(".*");
            } else {
                regex.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.compile(regex.append('$').toString());
    }

    /** IPv4 CIDR；IPv6 只支持精确与通配，不做前缀计算 */
    private static boolean matchCidr(String rule, String ip) {
        int idx = rule.indexOf('/');
        String base = rule.substring(0, idx);
        int bits;
        try {
            bits = Integer.parseInt(rule.substring(idx + 1).trim());
        } catch (NumberFormatException e) {
            return false;
        }
        if (bits < 0 || bits > 32) {
            return false;
        }
        Long baseLong = ipv4ToLong(base);
        Long ipLong = ipv4ToLong(ip);
        if (baseLong == null || ipLong == null) {
            return false;
        }
        long mask = bits == 0 ? 0L : (0xFFFFFFFFL << (32 - bits)) & 0xFFFFFFFFL;
        return (baseLong & mask) == (ipLong & mask);
    }

    private static Long ipv4ToLong(String ip) {
        if (StrUtil.isBlank(ip)) {
            return null;
        }
        String[] parts = ip.trim().split("\\.");
        if (parts.length != 4) {
            return null;
        }
        long value = 0L;
        for (String part : parts) {
            int octet;
            try {
                octet = Integer.parseInt(part);
            } catch (NumberFormatException e) {
                return null;
            }
            if (octet < 0 || octet > 255) {
                return null;
            }
            value = (value << 8) | octet;
        }
        return value;
    }

    // ---------------------------------------------------------------- 规范化

    /** 去掉端口、方括号，IPv4-mapped IPv6 转 IPv4 */
    private static String normalize(String ip) {
        if (StrUtil.isBlank(ip)) {
            return "";
        }
        String s = ip.trim();
        if (s.startsWith("[")) {
            int end = s.indexOf(']');
            if (end > 0) {
                s = s.substring(1, end);
            }
        } else if (s.indexOf(':') > 0 && s.indexOf(':') == s.lastIndexOf(':')) {
            // 单个冒号才当端口剥（IPv6 会有多个冒号）
            s = s.substring(0, s.indexOf(':'));
        }
        String lower = s.toLowerCase();
        if (lower.startsWith("::ffff:") && lower.indexOf('.') > 0) {
            s = s.substring(7);
        }
        if ("0:0:0:0:0:0:0:1".equals(s) || "::1".equals(s)) {
            return "127.0.0.1";
        }
        return s;
    }

    private static String normalizeRule(String rule) {
        String s = normalize(rule);
        return StrUtil.isBlank(s) ? "" : s.trim();
    }

    private static boolean isLoopback(String ip) {
        if (StrUtil.isBlank(ip)) {
            return false;
        }
        return ip.startsWith("127.") || "127.0.0.1".equals(ip) || "::1".equals(ip) || "localhost".equalsIgnoreCase(ip);
    }

    /** 规则合法性：精确 IP、带 * 的通配、IPv4 CIDR 三者之一 */
    private static boolean isValidRule(String rule) {
        if (rule.indexOf('*') >= 0) {
            return true;
        }
        if (rule.indexOf('/') > 0) {
            String[] parts = rule.split("/");
            if (parts.length != 2 || ipv4ToLong(parts[0]) == null) {
                return false;
            }
            try {
                int bits = Integer.parseInt(parts[1].trim());
                return bits >= 0 && bits <= 32;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        // 精确匹配：v4 或 v6 都接受，至少得有冒号或点
        return rule.indexOf('.') > 0 || rule.indexOf(':') > 0;
    }

    // ---------------------------------------------------------------- 持久化

    private static synchronized void load() {
        File file = new File(FILE_NAME);
        if (!file.exists() || file.length() == 0) {
            return;
        }
        try {
            JSONObject json = JSONUtil.parseObj(FileUtil.readUtf8String(file));
            JSONArray arr = json.getJSONArray("entries");
            if (arr != null) {
                long now = System.currentTimeMillis();
                for (int i = 0; i < arr.size(); i++) {
                    JSONObject item = arr.getJSONObject(i);
                    if (item == null) continue;
                    String rule = normalizeRule(item.getStr("rule"));
                    if (StrUtil.isBlank(rule)) continue;
                    long expireAt = item.getLong("expireAt", 0L);
                    if (expireAt > 0 && expireAt <= now) {
                        continue;
                    }
                    ENTRIES.put(rule, new Entry(rule,
                            item.getStr("reason", ""),
                            item.getLong("createdAt", now),
                            expireAt,
                            item.getStr("addedBy", "")));
                }
            }
            log.info("IP 黑名单已加载：{} 条规则", ENTRIES.size());
        } catch (Exception e) {
            log.warn("IP 黑名单解析失败，按空表启动：{}", e.getMessage());
        }
    }

    private static synchronized void save() {
        try {
            JSONObject json = new JSONObject();
            JSONArray arr = new JSONArray();
            for (Entry e : ENTRIES.values()) {
                JSONObject item = new JSONObject();
                item.set("rule", e.rule);
                item.set("reason", e.reason);
                item.set("createdAt", e.createdAt);
                item.set("expireAt", e.expireAt);
                item.set("addedBy", e.addedBy);
                arr.add(item);
            }
            json.set("entries", arr);
            json.set("updatedAt", System.currentTimeMillis());

            File file = new File(FILE_NAME);
            File tmp = new File(FILE_NAME + ".tmp");
            FileUtil.writeString(JSONUtil.toJsonPrettyStr(json), tmp, StandardCharsets.UTF_8);
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception moveError) {
                // 目标被占用（比如杀毒软件扫描）时退化为覆盖写
                FileUtil.copy(tmp, file, true);
                FileUtil.del(tmp);
            }
        } catch (Exception e) {
            log.error("IP 黑名单写入失败，本次改动仅在内存生效：{}", e.getMessage());
        }
    }

    /**
     * 启动定期清理：每 5 分钟清掉到期的规则并落盘。
     * <p>黑名单是每次请求都要查的热点，清理不能挂在请求路径上；到期的规则留着也不会误伤
     * （{@link #isBlocked} 里仍会按 expireAt 跳过），所以定时清就够。
     * <p>任务按需启停：有规则才跑，清空后自己停掉，避免长期挂机时空转。
     */
    private static void ensureCleanupTask() {
        CronTask task = cleanupTask;
        if (task != null && task.isRunning()) {
            return;
        }
        synchronized (CLEANUP_LOCK) {
            task = cleanupTask;
            if (task != null && task.isRunning()) {
                return;
            }
            try {
                task = new CronTask("IP黑名单定期清理", CLEANUP_CRON, IpBlacklist::doCleanup);
                task.start();
                cleanupTask = task;
                log.info("IP 黑名单定期清理已启动：{}", CLEANUP_CRON);
            } catch (Throwable e) {
                log.warn("IP 黑名单定期清理启动失败，退化为请求时清理：{}", e.getMessage());
            }
        }
    }

    /**
     * 停止清理任务；黑名单再次有规则时由 {@link #ensureCleanupTask()} 重新拉起
     */
    private static void stopCleanupTask(String reason) {
        synchronized (CLEANUP_LOCK) {
            CronTask task = cleanupTask;
            if (task == null) {
                return;
            }
            cleanupTask = null;
            task.stop();
            log.info("IP 黑名单定期清理已停止（{}），下次拉黑时自动重启", reason);
        }
    }

    /**
     * 一次定时清理：只有确实移除规则时才落盘，没有变化就不产生 IO。
     * <p>清空后立刻停掉任务；停下的一瞬间可能刚好有并发拉黑插入新规则，所以停完再复查一次。
     */
    private static void doCleanup() {
        try {
            int removed = cleanupExpired();
            if (removed > 0) {
                save();
                log.info("IP 黑名单定时清理：移除 {} 条到期规则（剩余 {} 条）", removed, ENTRIES.size());
            }
            if (ENTRIES.isEmpty()) {
                stopCleanupTask("黑名单已空");
                if (!ENTRIES.isEmpty()) {
                    ensureCleanupTask();
                }
            }
        } catch (Throwable e) {
            log.error("IP 黑名单定时清理失败", e);
        }
    }

    /**
     * 清掉已到期的规则（只动内存，落盘由调用方决定）
     *
     * @return 移除的条数
     */
    private static synchronized int cleanupExpired() {
        long now = System.currentTimeMillis();
        int before = ENTRIES.size();
        ENTRIES.entrySet().removeIf(entry -> entry.getValue().expireAt > 0
                && entry.getValue().expireAt <= now);
        return before - ENTRIES.size();
    }

    /** 一条黑名单规则 */
    private static final class Entry {
        private final String rule;
        private final String reason;
        private final long createdAt;
        private final long expireAt;
        private final String addedBy;

        private Entry(String rule, String reason, long createdAt, long expireAt, String addedBy) {
            this.rule = rule;
            this.reason = reason;
            this.createdAt = createdAt;
            this.expireAt = expireAt;
            this.addedBy = addedBy;
        }
    }
}