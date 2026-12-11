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
import java.util.Date;
import java.util.List;
import java.util.Map;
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

    private CookieJar() {
    }

    /** 单个平台的 Cookie 槽位 */
    private static final class Entry {
        volatile String cookie;
        volatile String user;
        volatile long version;
        volatile long lastSyncAt;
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
     * 每个直播间一个独立 context，但都从同一份主 Cookie 派生；
     * 房间自己配了 Cookie 时优先用房间的（不落盘，避免污染全局）。
     *
     * @param content  浏览器上下文包装
     * @param platform 平台
     * @param override 房间级 Cookie，可空
     */
    public static void applyTo(BrowserContent content, CookiePlatform platform, String override) {
        if (content == null || platform == null) {
            return;
        }
        boolean fromJar = StrUtil.isBlank(override);
        String target = fromJar ? get(platform) : override.trim();
        if (StrUtil.isBlank(target)) {
            return;
        }
        long version = fromJar ? version(platform) : -1L;
        if (target.equals(content.getCookie()) && content.getCookieVersion() == version) {
            return;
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
     * 页面处理完成后回写 Cookie：把页面轮换出的 ttwid/msToken 等新值同步回主 Cookie，
     * 其它直播间下一轮就能复用，不用各自重新登录。
     * <p>
     * 只回写「来自主 Cookie」的上下文，房间自带 Cookie 的不回写；掉登录态的 Cookie 也不回写。
     */
    public static void syncFrom(BrowserContent content, CookiePlatform platform) {
        if (content == null || platform == null) {
            return;
        }
        Entry e = entry(platform);
        long now = System.currentTimeMillis();
        if (now - e.lastSyncAt < SYNC_MIN_INTERVAL_MS) {
            return;
        }
        if (!content.isCookieFromJar()) {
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
        e.lastSyncAt = now;
        if (cookieStr.equals(e.cookie)) {
            return;
        }
        boolean onlyRotated = !cookieStr.equals(content.getCookie());
        put(platform, cookieStr, e.user, true);
        if (onlyRotated) {
            log.debug("{} Cookie 已随页面轮换回写（{} 字符）", platform.getFilePrefix(), cookieStr.length());
        }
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
     */
    public static Path writeFile(CookiePlatform platform, String cookie, String user) {
        try {
            Path dir = Paths.get(COOKIE_DIR);
            Files.createDirectories(dir);
            Path latest = dir.resolve(platform.getFilePrefix() + COOKIE_SUFFIX);
            writeAtomically(latest, cookie);
            Path snapshot = null;
            if (StrUtil.isNotBlank(user)) {
                String safeUser = user.replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
                snapshot = dir.resolve(platform.getFilePrefix() + "-" + safeUser + COOKIE_SUFFIX);
                writeAtomically(snapshot, cookie);
            }
            StringBuilder meta = new StringBuilder();
            meta.append("{\"platform\":\"").append(platform.getFilePrefix()).append("\",")
                    .append("\"user\":\"").append(user == null ? "" : user.replace("\"", "\\\"")).append("\",")
                    .append("\"savedAt\":\"").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date())).append("\",")
                    .append("\"length\":").append(cookie.length()).append("}");
            writeAtomically(dir.resolve(platform.getFilePrefix() + ".json"), meta.toString());
            return latest;
        } catch (Exception e) {
            log.warn("保存 {} Cookie 失败：{}", platform.getFilePrefix(), e.getMessage());
            return null;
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
