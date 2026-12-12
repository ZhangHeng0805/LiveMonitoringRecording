package cn.zhangheng.browser.cookie;

import cn.hutool.core.util.StrUtil;
import cn.zhangheng.browser.bean.BrowserContent;
import cn.zhangheng.browser.util.BrowserUtil;
import com.microsoft.playwright.BrowserContext;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 平台级 Cookie 池：一个平台一份「主 Cookie」，所有直播间共用。
 * <p>
 * 解决两个老问题：
 * <ol>
 *   <li><b>Cookie 不能复用</b>：以前每个直播间只在上下文里注入一次静态 Cookie
 *       （{@code if (getCookie() != null) return;}），页面自己轮换出的 ttwid/msToken 不会回写，
 *       于是换个直播间就拿着过期的设备指纹去请求，表现为「一份 Cookie 只能在一个直播间用」。
 *       现在所有上下文从同一份主 Cookie 派生，页面轮换出的新值会节流回写，其它直播间下一轮就用上；</li>
 *   <li><b>登录后还得手改配置</b>：登录脚本直接写 {@code cookie/<Platform>.cookie}（最新）和
 *       {@code cookie/<Platform>-<账号>.cookie}（账号快照），配置里写 {@code file:cookie/DouYin.cookie}
 *       就能一直指向最近一次登录。</li>
 * </ol>
 * 进程内只保留内存副本 + 版本号，读文件只在内存为空时发生，避免每开一个页面就读盘。
 *
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/12/11 星期五
 * @version: 1.0
 * @description: 平台级 Cookie 池
 */
@Slf4j
public final class CookieJar {

    /** Cookie 文件目录，与 Constant.CookieFileSuffix 的约定一致 */
    public static final String COOKIE_DIR = "cookie";
    public static final String COOKIE_SUFFIX = ".cookie";

    /** 页面轮换出的 Cookie 回写最小间隔：太频繁会把磁盘写爆，也太容易被风控注意到 */
    private static final long SYNC_MIN_INTERVAL_MS = 30_000L;

    private static final Map<CookiePlatform, Entry> JARS = new ConcurrentHashMap<>();
    private static final AtomicLong VERSION_SEQ = new AtomicLong(0);
    /** 每个上下文的最近回写时间：节流按房间算，避免一个房间把其它房间压住 */
    private static final Map<BrowserContent, Long> LAST_SYNC = Collections.synchronizedMap(new WeakHashMap<BrowserContent, Long>());

    private CookieJar() {
    }

    /** 单个平台的 Cookie 槽位 */
    private static final class Entry {
        volatile String cookie;
        volatile String user;
        volatile long version;
    }

    private static Entry entry(CookiePlatform platform) {
        return JARS.computeIfAbsent(platform, k -> new Entry());
    }

    /**
     * 取平台主 Cookie：内存优先，内存为空时从 {@code cookie/<Platform>.cookie} 读一次。
     *
     * @return 可能为 null（未登录过）
     */
    public static String get(CookiePlatform platform) {
        if (platform == null) {
            return null;
        }
        Entry e = entry(platform);
        if (StrUtil.isNotBlank(e.cookie)) {
            return e.cookie;
        }
        synchronized (e) {
            if (StrUtil.isNotBlank(e.cookie)) {
                return e.cookie;
            }
            String loaded = readLatestFile(platform);
            if (StrUtil.isNotBlank(loaded)) {
                e.cookie = loaded;
                e.version = VERSION_SEQ.incrementAndGet();
                log.info("已加载 {} Cookie（{} 字符）", platform.getFilePrefix(), loaded.length());
            }
            return e.cookie;
        }
    }

    /**
     * 当前内存里的 Cookie 版本号：页面注入时用它判断「是否需要重新注入」
     */
    public static long version(CookiePlatform platform) {
        return platform == null ? -1L : entry(platform).version;
    }

    public static String getUser(CookiePlatform platform) {
        return platform == null ? null : entry(platform).user;
    }

    /**
     * 设置平台主 Cookie
     *
     * @param platform 平台
     * @param cookie   Cookie 串
     * @param user     账号标识（可空）
     * @param persist  是否落盘
     */
    public static void put(CookiePlatform platform, String cookie, String user, boolean persist) {
        if (platform == null || StrUtil.isBlank(cookie)) {
            return;
        }
        Entry e = entry(platform);
        synchronized (e) {
            e.cookie = cookie.trim();
            if (StrUtil.isNotBlank(user) && !"null".equals(user)) {
                e.user = user;
            }
            e.version = VERSION_SEQ.incrementAndGet();
            if (persist) {
                writeFile(platform, e.cookie, e.user);
            }
        }
    }

    /**
     * 把主 Cookie 注入上下文。
     * <p>
     * 关键规则（同一个账号并发跑多个直播间时靠它兜底）：
     * <ul>
     *   <li><b>新上下文</b>：整份注入，从同一份登录态起步；</li>
     *   <li><b>已有上下文的运行中</b>：只同步账号级 Cookie（sessionid / SESSDATA / passToken 等），
     *       用来接住「重新登录 / 续期」；{@code ttwid}、{@code msToken} 这类设备指纹保持本上下文自己的，
     *       不被别的直播间来回覆盖，否则一个上下文里的指纹反复横跳，比稳定不变更可疑；</li>
     *   <li><b>账号不同</b>：直接不注入，绝不把 A 账号的登录态灌进 B 账号的房间。</li>
     * </ul>
     *
     * @param content  浏览器上下文包装
     * @param platform 平台
     * @param override 房间级 Cookie，可空
     */
    public static void applyTo(BrowserContent content, CookiePlatform platform, String override) {
        applyTo(content, platform, override, false);
    }

    /**
     * @param force true 表示无条件整份覆盖（上下文刚重建、用户手动强制刷新时用）
     */
    public static void applyTo(BrowserContent content, CookiePlatform platform, String override, boolean force) {
        if (content == null || platform == null) {
            return;
        }
        boolean fromJar = StrUtil.isBlank(override);
        String target = fromJar ? get(platform) : override.trim();
        if (StrUtil.isBlank(target)) {
            return;
        }
        long version = fromJar ? version(platform) : -1L;

        String current = content.getCookie();
        if (!force && StrUtil.isNotBlank(current)) {
            if (target.equals(current)) {
                return;
            }
            if (!fromJar) {
                // 房间指定了 Cookie 且已注入：这间房就用它，不被池里那份顶掉
                return;
            }
            if (platform.hasLoginMark(current)) {
                String curAccount = platform.accountId(current);
                String jarAccount = platform.accountId(target);
                if (curAccount != null && jarAccount != null && !curAccount.equals(jarAccount)) {
                    log.warn("{} 主 Cookie 已换成另一个账号，当前上下文保持不变（避免打断正在监听的直播间）",
                            platform.getFilePrefix());
                    return;
                }
                // 同账号：只把账号级键的新值并进来，设备指纹沿用本上下文的
                String refreshed = merge(current, target, platform);
                if (refreshed.equals(current)) {
                    return;
                }
                log.info("{} 账号 Cookie 已续期，同步到运行中的直播间上下文", platform.getFilePrefix());
                target = refreshed;
            }
        }

        for (String domain : platform.getDomains()) {
            try {
                content.setCookie(domain, target);
            } catch (Exception e) {
                // 单个域注入失败不影响其它域
                log.debug("注入 {} Cookie 到 {} 失败：{}", platform.getFilePrefix(), domain, e.getMessage());
            }
        }
        content.markCookieSource(target, version, fromJar);
        log.debug("已注入 {} Cookie，来源={}，版本={}", platform.getFilePrefix(), fromJar ? "jar" : "room", version);
    }

    /**
     * 把一份<b>游客</b> Cookie 注入上下文：只往这个域写值，不进池、不参与回写、不做版本判断。
     * 用于「不需要身份但要过风控」的只读页面（如抖音作品解析），避免动用任何登录账号。
     */
    public static void applyGuestTo(BrowserContent content, CookiePlatform platform, String guestCookie) {
        if (content == null || platform == null || StrUtil.isBlank(guestCookie)) {
            return;
        }
        String target = guestCookie.trim();
        for (String domain : platform.getDomains()) {
            try {
                content.setCookie(domain, target);
            } catch (Exception e) {
                log.debug("注入 {} 游客 Cookie 到 {} 失败：{}", platform.getFilePrefix(), domain, e.getMessage());
            }
        }
        log.debug("已注入 {} 游客 Cookie（不落池、不回写）", platform.getFilePrefix());
    }

    /**
     * 合并两份 Cookie，规则：
     * <ol>
     *   <li>base 里没有的键直接补进来（新学到的键）；</li>
     *   <li>账号级键（sessionid / SESSDATA / passToken / userId …）用 incoming 的新值，接住续期；</li>
     *   <li>其余设备级键（ttwid、msToken、buvid3 …）只在 base 缺失时取 incoming，
     *       否则保留 base —— 两个直播间各跑各的指纹，互不覆盖。</li>
     * </ol>
     * 用途：把主 Cookie 同步进<b>运行中</b>的上文时，保住这个上下文自己的设备指纹。
     */
    public static String merge(String base, String incoming, CookiePlatform platform) {
        if (StrUtil.isBlank(base)) {
            return incoming;
        }
        if (StrUtil.isBlank(incoming)) {
            return base;
        }
        LinkedHashMap<String, String> merged = parse(base);
        LinkedHashMap<String, String> extra = parse(incoming);
        for (Map.Entry<String, String> entry : extra.entrySet()) {
            String key = entry.getKey();
            if (!merged.containsKey(key) || platform.isAccountCookie(key)) {
                merged.put(key, entry.getValue());
            }
        }
        return join(merged);
    }

    /**
     * 回写用的合并：incoming 全量胜出，只保留 base 独有的键。
     * <p>
     * 主 Cookie 是「新直播间的起点」，应当拿到最新设备指纹与账号态；
     * 这里全量更新不会影响任何运行中的上下文（那些上下文只在账号续期时被局部同步）。
     */
    public static String mergeLatest(String base, String incoming) {
        if (StrUtil.isBlank(base)) {
            return incoming;
        }
        if (StrUtil.isBlank(incoming)) {
            return base;
        }
        LinkedHashMap<String, String> merged = parse(base);
        merged.putAll(parse(incoming));
        return join(merged);
    }

    private static String join(LinkedHashMap<String, String> map) {
        StringBuilder sb = new StringBuilder(256);
        for (Map.Entry<String, String> entry : map.entrySet()) {
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append(entry.getKey()).append('=').append(entry.getValue());
        }
        return sb.toString();
    }

    /**
     * 解析成有序 Map；同名键后出现的覆盖先出现的（同一 Cookie 名多域重复时值通常一致）
     */
    private static LinkedHashMap<String, String> parse(String cookieStr) {
        LinkedHashMap<String, String> map = new LinkedHashMap<>();
        if (StrUtil.isBlank(cookieStr)) {
            return map;
        }
        for (String part : cookieStr.split(";")) {
            String item = part.trim();
            if (item.isEmpty()) {
                continue;
            }
            int eq = item.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            map.put(item.substring(0, eq).trim(), item.substring(eq + 1).trim());
        }
        return map;
    }

    /**
     * 页面处理完成后回写 Cookie。
     * <p>
     * 只回写「来自主 Cookie」的上下文；掉登录态的不回写；<b>账号不一致的绝不回写</b>
     * （否则一个房间换号登录会把其它房间的登录态一起污染）。
     * 回写是「合并」而不是整串覆盖，所以两个直播间各自的 ttwid / msToken 不会互相顶掉。
     */
    public static void syncFrom(BrowserContent content, CookiePlatform platform) {
        if (content == null || platform == null) {
            return;
        }
        if (!content.isCookieFromJar()) {
            return;
        }
        // 节流按上下文算：一个房间回写过，不该害得另一个房间 30 秒内写不进来
        Long last = LAST_SYNC.get(content);
        long now = System.currentTimeMillis();
        if (last != null && now - last < SYNC_MIN_INTERVAL_MS) {
            return;
        }
        String cookieStr;
        try {
            BrowserContext context = content.getContext();
            if (context == null) {
                return;
            }
            List<com.microsoft.playwright.options.Cookie> cookies = context.cookies();
            cookieStr = BrowserUtil.toCookieStr(cookies);
        } catch (Exception ex) {
            log.debug("读取页面 Cookie 失败：{}", ex.getMessage());
            return;
        }
        if (StrUtil.isBlank(cookieStr) || !platform.hasLoginMark(cookieStr)) {
            // 掉登录态/半初始化：宁可不写，也不要拿坏 Cookie 覆盖能用的那份
            return;
        }
        Entry e = entry(platform);
        String base = e.cookie;
        String baseAccount = platform.accountId(base);
        String incomingAccount = platform.accountId(cookieStr);
        if (baseAccount != null && incomingAccount != null && !baseAccount.equals(incomingAccount)) {
            LAST_SYNC.put(content, now);
            log.warn("{} 页面 Cookie 属于另一个账号（{} != {}），跳过回写",
                    platform.getFilePrefix(), baseAccount, incomingAccount);
            return;
        }
        String merged = mergeLatest(base, cookieStr);
        LAST_SYNC.put(content, now);
        if (merged.equals(base)) {
            return;
        }
        put(platform, merged, e.user, true);
        log.debug("{} Cookie 已合并回写（{} 字符，来源上下文版本 {}）",
                platform.getFilePrefix(), merged.length(), content.getCookieVersion());
    }

    /**
     * 从页面上下文取当前 Cookie 串（供直连 WebSocket/HTTP 时使用）
     */
    public static String cookieOf(BrowserContext context) {
        if (context == null) {
            return null;
        }
        try {
            return BrowserUtil.toCookieStr(context.cookies());
        } catch (Exception e) {
            return null;
        }
    }

    /* ---------------- 文件读写 ---------------- */

    /**
     * 落盘：{@code cookie/<Platform>.cookie} 永远是最新的一份，
     * 同时保留 {@code cookie/<Platform>-<账号>.cookie} 账号快照，写 {@code .json} 记录账号与时间。
     * <p>
     * 快照按<b>账号 ID</b>命名（不是昵称），并且写入后把同一账号的旧快照清掉：
     * 同一个账号反复登录、改昵称，都不会在 cookie 目录里留下新旧两份，账号池也就不会把同一账号当成两个。
     */
    public static Path writeFile(CookiePlatform platform, String cookie, String user) {
        try {
            Path dir = Paths.get(COOKIE_DIR);
            Files.createDirectories(dir);
            Path latest = dir.resolve(platform.getFilePrefix() + COOKIE_SUFFIX);
            writeAtomically(latest, cookie);
            String account = platform.accountId(cookie);
            if (StrUtil.isNotBlank(account)) {
                // 账号 ID 稳定，用它当文件名，改昵称也不会多出一份
                writeSnapshot(dir, platform, account, cookie, user, account);
            } else if (StrUtil.isNotBlank(user)) {
                writeSnapshot(dir, platform, user, cookie, user, null);
            }
            if (StrUtil.isNotBlank(account)) {
                pruneSameAccount(platform, dir, account, cookie);
            }
            // 最新一份的元信息，顺便把昵称一起存下来
            writeMeta(latest, platform, user, account, cookie.length());
            return latest;
        } catch (Exception e) {
            log.warn("保存 {} Cookie 失败：{}", platform.getFilePrefix(), e.getMessage());
            return null;
        }
    }

    private static String safeFileName(String name) {
        return name.replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
    }

    /** 账号快照 + 同名元信息（面板选 Cookie 时要显示昵称） */
    private static void writeSnapshot(Path dir, CookiePlatform platform, String namePart,
                                      String cookie, String user, String account) throws IOException {
        Path snapshot = dir.resolve(platform.getFilePrefix() + "-" + safeFileName(namePart) + COOKIE_SUFFIX);
        writeAtomically(snapshot, cookie);
        writeMeta(snapshot, platform, user, account, cookie.length());
    }

    /**
     * 元信息文件：与 Cookie 文件同名、扩展名换成 {@code .json}（{@code DouYin.cookie → DouYin.json}）。
     * 老版本只在平台级写过一份，读的时候可以当作兜底。
     */
    public static Path metaPathOf(Path cookieFile) {
        String name = cookieFile.getFileName().toString();
        if (name.endsWith(COOKIE_SUFFIX)) {
            name = name.substring(0, name.length() - COOKIE_SUFFIX.length());
        }
        return cookieFile.resolveSibling(name + ".json");
    }

    /** 昵称/账号/时间只写元信息，绝不写进 Cookie 文件本身 */
    private static void writeMeta(Path cookieFile, CookiePlatform platform, String user,
                                  String account, int length) throws IOException {
        StringBuilder meta = new StringBuilder();
        meta.append("{\"platform\":\"").append(platform.getFilePrefix()).append("\",")
                .append("\"user\":\"").append(escapeJson(user)).append("\",")
                .append("\"account\":\"").append(account == null ? "" : account).append("\",")
                .append("\"savedAt\":\"").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date())).append("\",")
                .append("\"length\":").append(length).append("}");
        writeAtomically(metaPathOf(cookieFile), meta.toString());
    }

    private static String escapeJson(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /**
     * 删掉同一账号的历史快照（按文件内容里的账号 ID 认，不认文件名，昵称命名的老文件也能清掉）。
     */
    private static void pruneSameAccount(CookiePlatform platform, Path dir, String account, String keepCookie) {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, platform.getFilePrefix() + "-*" + COOKIE_SUFFIX)) {
            for (Path path : stream) {
                String content = readQuietly(path);
                if (StrUtil.isBlank(content) || content.equals(keepCookie)) {
                    continue;
                }
                String fileAccount = platform.accountId(content);
                if (account.equals(fileAccount)) {
                    try {
                        Files.deleteIfExists(path);
                        Files.deleteIfExists(metaPathOf(path));
                        log.info("清理同一账号的历史 Cookie 快照：{}", path.getFileName());
                    } catch (IOException e) {
                        log.warn("清理历史 Cookie 快照失败：{}（{}）", path.getFileName(), e.getMessage());
                    }
                }
            }
        } catch (IOException e) {
            log.debug("扫描 {} Cookie 快照失败：{}", platform.getFilePrefix(), e.getMessage());
        }
    }

    /**
     * 读取最新 Cookie：优先 {@code <Platform>.cookie}，没有就取最近的 {@code <Platform>-*.cookie}
     */
    private static String readLatestFile(CookiePlatform platform) {
        Path dir = Paths.get(COOKIE_DIR);
        if (!Files.isDirectory(dir)) {
            return null;
        }
        Path latest = dir.resolve(platform.getFilePrefix() + COOKIE_SUFFIX);
        String content = readQuietly(latest);
        if (StrUtil.isNotBlank(content)) {
            return content;
        }
        Path newest = null;
        long newestTime = Long.MIN_VALUE;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, platform.getFilePrefix() + "-*" + COOKIE_SUFFIX)) {
            for (Path path : stream) {
                long time = Files.getLastModifiedTime(path).toMillis();
                if (time > newestTime) {
                    newestTime = time;
                    newest = path;
                }
            }
        } catch (IOException e) {
            log.debug("扫描 {} Cookie 文件失败：{}", platform.getFilePrefix(), e.getMessage());
        }
        return newest == null ? null : readQuietly(newest);
    }

    private static String readQuietly(Path path) {
        try {
            if (path == null || !Files.isRegularFile(path)) {
                return null;
            }
            byte[] bytes = Files.readAllBytes(path);
            String text = new String(bytes, StandardCharsets.UTF_8).trim();
            return StrUtil.isBlank(text) ? null : text;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 先写临时文件再原子替换，避免进程被杀时留下半截 Cookie
     */
    private static void writeAtomically(Path target, String content) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.write(tmp, content.getBytes(StandardCharsets.UTF_8));
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
