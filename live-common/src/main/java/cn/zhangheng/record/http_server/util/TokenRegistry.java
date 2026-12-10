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
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 令牌注册表：给 JWT 加上「版本号 + 单令牌吊销」能力。
 * <p>
 * 背景：令牌是无状态的，签发后服务端本来无从干预，泄露了只能等它自然过期。
 * 这里用两把锁补上：
 * <ul>
 *   <li><b>版本号（ver）</b>：签发时把当前版本写进载荷，校验时要求与注册表版本一致。
 *       调用 {@link #revokeAll()} 把版本 +1，此前签发的所有令牌（含普通令牌、秘钥令牌）
 *       立刻全部失效，等于「一键让所有设备下线」；</li>
 *   <li><b>令牌标识（jti）</b>：每个令牌唯一，吊销时把 jti 记入黑名单直到它自然过期，
 *       用于「单点失效」，不影响其它设备。</li>
 * </ul>
 * 状态落在程序目录的 {@code token-registry.json}，重启后仍然生效；
 * 写盘失败只记日志，退化为内存态，不影响接口可用性。
 *
 * @author: ZhangHeng
 */
@Slf4j
public final class TokenRegistry {

    /** 注册表文件（程序工作目录） */
    private static final String FILE_NAME = "token-registry.json";
    /** 定期清理表达式：每 5 分钟整（Quartz 风格：秒 分 时 日 月 周） */
    private static final String CLEANUP_CRON = "0 0/5 * * * ?";
    /** 签发记录最多保留条数（普通令牌签发频繁，超出按先过期先淘汰） */
    private static final int MAX_ISSUED = 300;
    /** 已过期令牌在列表里再多留一会儿，方便看清「刚失效的是谁」 */
    private static final long ISSUED_RETAIN_AFTER_EXPIRE_SEC = 3600L;

    private static final AtomicLong VERSION = new AtomicLong(0L);
    /** jti → 过期时间（秒级时间戳） */
    private static final Map<String, Long> REVOKED = new ConcurrentHashMap<>();
    /** jti → 签发记录，用于令牌列表展示与选择吊销 */
    private static final Map<String, IssuedToken> ISSUED = new ConcurrentHashMap<>();
    /** 签发登记是高频动作，落盘做合并，避免每个令牌都写一次文件 */
    private static final ScheduledExecutorService SAVE_POOL = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "token-registry-save");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicBoolean SAVE_PENDING = new AtomicBoolean(false);
    /** 定期清理任务（持有引用，避免被回收） */
    private static volatile CronTask cleanupTask;
    /** 按需启停清理任务的互斥锁：防止并发签发同时拉起两个任务 */
    private static final Object CLEANUP_LOCK = new Object();

    static {
        load();
        // 只有从文件里恢复了历史记录才需要清理；否则等第一次签发令牌再懒启动
        if (hasEntries()) {
            ensureCleanupTask();
        }
    }

    private TokenRegistry() {
    }

    /**
     * 当前令牌版本：签发令牌时写进载荷，校验时比对
     */
    public static long currentVersion() {
        return VERSION.get();
    }

    /**
     * 载荷里的版本是否仍然有效（吊销全部之后旧版本一律拒绝）
     */
    public static boolean acceptVersion(long version) {
        return version == VERSION.get();
    }

    /**
     * 该 jti 是否已被单点吊销。
     * <p>这里是每次令牌校验都会走的热点，只做一次 map 查询；
     * 过期记录的清理交给 {@link #cleanupTask}，不占请求线程。
     */
    public static boolean isRevoked(String jti) {
        if (StrUtil.isBlank(jti) || REVOKED.isEmpty()) {
            return false;
        }
        return REVOKED.containsKey(jti.trim());
    }

    /**
     * 吊销全部令牌：版本 +1，清空黑名单（旧版本令牌已被版本号挡掉）
     *
     * @return 新版本号
     */
    public static synchronized long revokeAll() {
        long version = VERSION.incrementAndGet();
        REVOKED.clear();
        // 旧版本令牌已经通不过版本校验，签发记录一起清掉，列表不会出现一堆「必然失效」的行
        ISSUED.clear();
        save();
        // 表已经空了，清理任务没有再跑的必要
        stopCleanupTask("已吊销全部令牌");
        log.warn("已吊销全部令牌，令牌版本升级为 {}", version);
        return version;
    }

    /**
     * 单点吊销：只让指定 jti 失效，直到它自己过期
     *
     * @param jti         令牌标识
     * @param expireAtSec 该令牌的 exp（秒）；不传则按秘钥令牌默认有效期兜底
     * @return 是否记录成功
     */
    public static synchronized boolean revoke(String jti, long expireAtSec) {
        if (StrUtil.isBlank(jti)) {
            return false;
        }
        long nowSec = System.currentTimeMillis() / 1000;
        long exp = expireAtSec > nowSec ? expireAtSec : nowSec + 7200L;
        REVOKED.put(jti.trim(), exp);
        save();
        ensureCleanupTask();
        log.warn("已吊销令牌 jti={}，到期时间 {}", jti, exp);
        return true;
    }

    /**
     * 登记一次签发：令牌列表由此而来，吊销时才能「看见目标」
     *
     * @param jti 令牌标识
     * @param typ 令牌类型（api/public）
     * @param ver 签发时的版本号
     * @param iat 签发时间（秒）
     * @param exp 过期时间（秒）
     * @param ip  签发来源 IP
     * @param ua  签发来源 User-Agent
     */
    public static void register(String jti, String typ, long ver, long iat, long exp, String ip, String ua) {
        if (StrUtil.isBlank(jti)) {
            return;
        }
        ISSUED.put(jti.trim(), new IssuedToken(jti.trim(), typ, ver, iat, exp, ip, ua));
        trimIssued();
        scheduleSave();
        // 有记录了才需要到期清理
        ensureCleanupTask();
    }

    /**
     * 已签发令牌列表（排序：有效在前 → 秘钥优先 → 剩余时间长的在前）
     *
     * @param limit 最多返回条数
     */
    public static List<Map<String, Object>> list(int limit) {
        cleanupExpired();
        long nowSec = System.currentTimeMillis() / 1000;
        List<IssuedToken> all = new ArrayList<>(ISSUED.values());
        all.sort(Comparator
                // 有效令牌排前面，已过期的沉底
                .comparingInt((IssuedToken t) -> t.exp > nowSec ? 0 : 1)
                // 秘钥令牌排在普通令牌前面：吊销时先看到权限最大的那批
                .thenComparingInt((IssuedToken t) -> "api".equals(t.typ) ? 0 : 1)
                // 同组内剩余时间长的在前，等价于过期时间晚的在前
                .thenComparing(Comparator.comparingLong((IssuedToken t) -> t.exp).reversed()));

        int max = limit > 0 ? Math.min(limit, all.size()) : all.size();
        List<Map<String, Object>> out = new ArrayList<>(max);
        for (int i = 0; i < max; i++) {
            IssuedToken t = all.get(i);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("jti", t.jti);
            row.put("typ", t.typ);
            row.put("ver", t.ver);
            row.put("iat", t.iat);
            row.put("exp", t.exp);
            row.put("ip", t.ip);
            row.put("ua", t.ua);
            row.put("revoked", REVOKED.containsKey(t.jti));
            row.put("expired", t.exp <= nowSec);
            // 版本升级后旧记录已无意义，标出来免得用户以为还能吊销
            row.put("staleVersion", t.ver != VERSION.get());
            row.put("leftSec", Math.max(0L, t.exp - nowSec));
            out.add(row);
        }
        return out;
    }

    /**
     * 只保留最近的签发记录：先按过期时间淘汰，避免普通令牌把表撑爆
     */
    private static void trimIssued() {
        if (ISSUED.size() <= MAX_ISSUED) {
            return;
        }
        List<IssuedToken> all = new ArrayList<>(ISSUED.values());
        all.sort(Comparator.comparingLong(t -> t.exp));
        int overflow = ISSUED.size() - MAX_ISSUED;
        for (int i = 0; i < overflow && i < all.size(); i++) {
            ISSUED.remove(all.get(i).jti);
        }
    }

    /**
     * 注册表概况，给管理面板展示
     */
    public static Map<String, Object> stats() {
        cleanupExpired();
        long nowSec = System.currentTimeMillis() / 1000;
        long active = ISSUED.values().stream().filter(t -> t.exp > nowSec).count();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("version", VERSION.get());
        out.put("revokedCount", REVOKED.size());
        out.put("issuedCount", active);
        out.put("issuedTotal", ISSUED.size());
        out.put("registryFile", new File(FILE_NAME).getAbsolutePath());
        out.put("persisted", new File(FILE_NAME).exists());
        return out;
    }

    /**
     * 一条签发记录（不保存令牌本体，仅元信息）
     */
    public static final class IssuedToken {
        private final String jti;
        private final String typ;
        private final long ver;
        private final long iat;
        private final long exp;
        private final String ip;
        private final String ua;

        IssuedToken(String jti, String typ, long ver, long iat, long exp, String ip, String ua) {
            this.jti = jti;
            this.typ = typ;
            this.ver = ver;
            this.iat = iat;
            this.exp = exp;
            this.ip = ip;
            this.ua = ua;
        }
    }

    // ---------------------------------------------------------------- 持久化

    private static synchronized void load() {
        File file = new File(FILE_NAME);
        if (!file.exists() || file.length() == 0) {
            return;
        }
        try {
            JSONObject json = JSONUtil.parseObj(FileUtil.readUtf8String(file));
            VERSION.set(json.getLong("version", 0L));
            JSONObject revoked = json.getJSONObject("revoked");
            if (revoked != null) {
                long nowSec = System.currentTimeMillis() / 1000;
                for (String jti : revoked.keySet()) {
                    long exp = revoked.getLong(jti, 0L);
                    // 顺手清掉已经自然过期的记录，黑名单不会无限膨胀
                    if (exp > nowSec) {
                        REVOKED.put(jti, exp);
                    }
                }
            }
            log.info("令牌注册表已加载：版本 {}，吊销中 {} 个", VERSION.get(), REVOKED.size());
            // 签发记录：老版本文件里没有这段，按空列表处理
            JSONArray issued = json.getJSONArray("issued");
            if (issued != null) {
                long nowSec = System.currentTimeMillis() / 1000;
                for (int i = 0; i < issued.size(); i++) {
                    JSONObject item = issued.getJSONObject(i);
                    if (item == null) continue;
                    String jti = item.getStr("jti");
                    long exp = item.getLong("exp", 0L);
                    if (StrUtil.isBlank(jti) || exp + ISSUED_RETAIN_AFTER_EXPIRE_SEC < nowSec) {
                        continue;
                    }
                    ISSUED.put(jti, new IssuedToken(jti,
                            item.getStr("typ", ""),
                            item.getLong("ver", 0L),
                            item.getLong("iat", 0L),
                            exp,
                            item.getStr("ip", ""),
                            item.getStr("ua", "")));
                }
                trimIssued();
                log.info("令牌签发记录已加载：{} 条", ISSUED.size());
            }
        } catch (Exception e) {
            log.warn("令牌注册表解析失败，按空表启动：{}", e.getMessage());
        }
    }

    private static synchronized void save() {
        try {
            JSONObject json = new JSONObject();
            json.set("version", VERSION.get());
            JSONObject revoked = new JSONObject();
            for (Map.Entry<String, Long> entry : REVOKED.entrySet()) {
                revoked.set(entry.getKey(), entry.getValue());
            }
            json.set("revoked", revoked);

            JSONArray issuedArr = new JSONArray();
            for (IssuedToken token : ISSUED.values()) {
                JSONObject item = new JSONObject();
                item.set("jti", token.jti);
                item.set("typ", token.typ);
                item.set("ver", token.ver);
                item.set("iat", token.iat);
                item.set("exp", token.exp);
                item.set("ip", token.ip);
                item.set("ua", token.ua);
                issuedArr.add(item);
            }
            json.set("issued", issuedArr);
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
            log.error("令牌注册表写入失败，本次吊销仅在内存生效：{}", e.getMessage());
        }
    }

    /**
     * 签发登记触发的延迟落盘：2 秒内的多次登记合并成一次写文件
     */
    private static void scheduleSave() {
        if (!SAVE_PENDING.compareAndSet(false, true)) {
            return;
        }
        try {
            SAVE_POOL.schedule(() -> {
                SAVE_PENDING.set(false);
                save();
            }, 2, TimeUnit.SECONDS);
        } catch (Exception e) {
            // 调度器已关闭（进程退出中）时直接同步写一次
            SAVE_PENDING.set(false);
            save();
        }
    }

    /**
     * 启动定期清理：每 5 分钟清一次过期记录并落盘。
     * <p>放在 CronTask 里而不是请求路径上，原因有两条：清理不需要实时（过期 jti 留着也不会误判，
     * 令牌自身的 exp 已经挡住了）；清理必须连带写文件才能让内存和磁盘一致，而写盘是 IO，
     * 不该混进每次带令牌的请求。
     * <p>任务按需启停：注册表里有记录才跑，清空后自己停掉，避免长期挂机时空转。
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
                task = new CronTask("令牌注册表定期清理", CLEANUP_CRON, TokenRegistry::doCleanup);
                task.start();
                cleanupTask = task;
                log.info("令牌注册表定期清理已启动：{}", CLEANUP_CRON);
            } catch (Throwable e) {
                // 表达式非法或线程创建失败时不影响令牌校验，退化为「打开面板时清理」
                log.warn("令牌注册表定期清理启动失败，退化为请求时清理：{}", e.getMessage());
            }
        }
    }

    /**
     * 停止清理任务；注册表再次有记录时由 {@link #ensureCleanupTask()} 重新拉起
     */
    private static void stopCleanupTask(String reason) {
        synchronized (CLEANUP_LOCK) {
            CronTask task = cleanupTask;
            if (task == null) {
                return;
            }
            cleanupTask = null;
            task.stop();
            log.info("令牌注册表定期清理已停止（{}），下次签发令牌时自动重启", reason);
        }
    }

    private static boolean hasEntries() {
        return !REVOKED.isEmpty() || !ISSUED.isEmpty();
    }

    /**
     * 一次定时清理：只有确实移除记录时才落盘，没有变化就不产生 IO。
     * <p>清空后立刻停掉任务；停下的一瞬间可能刚好有并发签发插入新记录，所以停完再复查一次。
     */
    private static void doCleanup() {
        try {
            int removed = cleanupExpired();
            if (removed > 0) {
                save();
                log.info("令牌注册表定时清理：移除 {} 条过期记录（剩余 吊销 {} / 签发 {}）",
                        removed, REVOKED.size(), ISSUED.size());
            }
            if (!hasEntries()) {
                stopCleanupTask("注册表已清空");
                if (hasEntries()) {
                    ensureCleanupTask();
                }
            }
        } catch (Throwable e) {
            log.error("令牌注册表定时清理失败", e);
        }
    }

    /**
     * 清掉已过期记录（只动内存，落盘由调用方决定）
     *
     * @return 移除的条数
     */
    private static synchronized int cleanupExpired() {
        long nowSec = System.currentTimeMillis() / 1000;
        int before = REVOKED.size() + ISSUED.size();
        // 过期 jti 留着也通不过 exp 校验，黑名单不必保留
        REVOKED.entrySet().removeIf(entry -> entry.getValue() <= nowSec);
        // 签发记录多留 1 小时，方便在列表里看清「刚失效的是哪台设备」
        ISSUED.entrySet().removeIf(entry -> entry.getValue().exp + ISSUED_RETAIN_AFTER_EXPIRE_SEC <= nowSec);
        return before - (REVOKED.size() + ISSUED.size());
    }
}