package cn.zhangheng.browser.header;

import cn.hutool.core.util.StrUtil;
import cn.zhangheng.browser.cookie.CookieJar;
import cn.zhangheng.browser.cookie.CookiePlatform;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 浏览器身份（UA）的进程级索引：同一个 key 永远对应同一张脸，并且落盘，重启后不换脸。
 * <p>
 * 只有 UA 需要落盘：platform / sec-ch-ua / 视口都能从 UA 推导（{@link BrowserHeader#of(String)}）。
 * 查找顺序：这个 key 自己的身份 → 平台级身份（登录脚本用的那张脸）→ 随机新建。
 * 平台级兜底是为了让「登录时签发的 Cookie（ttwid/msToken）」和之后直播间上下文的 UA 保持一致。
 *
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/12/11 星期五
 * @version: 1.0
 * @description: 浏览器身份索引（UA 与 Cookie 指纹保持一致）
 */
@Slf4j
public final class BrowserHeaderStore {

    /** 只存 UA，省得 platform/sec-ch-ua 两头不一致 */
    private static final Path FILE = Paths.get(CookieJar.COOKIE_DIR, "browser-headers.json");
    private static final Map<String, BrowserHeader> CACHE = new ConcurrentHashMap<>();
    private static volatile boolean loaded = false;
    private static final Object WRITE_LOCK = new Object();

    private BrowserHeaderStore() {
    }

    /**
     * 取这个 key 的身份。
     * <p>
     * 三类 key：
     * <ol>
     *   <li><b>平台级</b>（{@code DouYin}）：登录脚本、账号 Cookie、接口请求共用这一张脸；</li>
     *   <li><b>平台别名</b>（{@code DouYin-ws-<账号>}、{@code DouYin-data-<账号>}）：不单独存脸，永远等于平台级，
     *       平台脸更新后这些上下文自动跟随，不会留下「旧 UA + 新 Cookie」的孤儿身份；</li>
     *   <li><b>独立 key</b>（{@code GuestDouYin-<房间>}）：每个房间自己一张脸，用满次数由 {@link #rotate(String)} 换新。</li>
     * </ol>
     */
    public static BrowserHeader getOrCreate(String key) {
        String k = normalize(key);
        load();
        String platform = aliasOf(k);
        if (platform != null && !platform.equals(k)) {
            // 兼容旧版本：别名 key 曾把平台脸复制一份落盘，这里顺手清掉，之后就只认平台级那张
            if (CACHE.remove(k) != null) {
                save();
            }
            return getOrCreate(platform);
        }
        BrowserHeader header = CACHE.get(k);
        if (header != null) {
            return header;
        }
        synchronized (BrowserHeaderStore.class) {
            header = CACHE.get(k);
            if (header != null) {
                return header;
            }
            header = pickUnused(k);
            CACHE.put(k, header);
            save();
            return header;
        }
    }

    /**
     * 给一个 key 换一张新脸，用于「游客用满次数换脸」。
     * <p>
     * 别名 key（{@code DouYin-ws-*} / {@code DouYin-data-*}）不换：它们跟着平台脸走，
     * 单独换会让已经保存的账号 Cookie（ttwid 由平台脸签发）和请求头 UA 对不上。
     *
     * @return 换完之后这个 key 实际使用的身份
     */
    public static BrowserHeader rotate(String key) {
        String k = normalize(key);
        load();
        String platform = aliasOf(k);
        if (platform != null && !platform.equals(k)) {
            log.debug("{} 跟随平台身份，不做单独换脸", k);
            return getOrCreate(platform);
        }
        synchronized (BrowserHeaderStore.class) {
            BrowserHeader old = CACHE.get(k);
            BrowserHeader fresh = pickUnused(k);
            CACHE.put(k, fresh);
            save();
            log.info("浏览器身份已更换：{} {} -> {}", k, old == null ? "（新建）" : old.toString(), fresh);
            return fresh;
        }
    }

    /**
     * 去掉一个 key 的身份（房间/账号被清理时调用，避免文件里堆用不到的条目）。
     * 别名 key 没有独立条目，直接返回 false。
     */
    public static boolean remove(String key) {
        String k = normalize(key);
        load();
        String alias = aliasOf(k);
        if (alias != null && !alias.equals(k)) {
            // 别名 key 没有独立条目，删掉的是平台脸，不能误删
            return false;
        }
        boolean removed = CACHE.remove(k) != null;
        if (removed) {
            save();
        }
        return removed;
    }

    private static String normalize(String key) {
        return StrUtil.isBlank(key) ? "default" : key;
    }

    /**
     * 随机取一张脸，优先避开当前已经被别的 key 占用的 UA；
     * UA 池只有二十多条，房间多到超过池子大小时允许重复。
     */
    private static BrowserHeader pickUnused(String key) {
        Set<String> used = new HashSet<>();
        for (Map.Entry<String, BrowserHeader> entry : CACHE.entrySet()) {
            if (!entry.getKey().equals(key)) {
                used.add(entry.getValue().getUserAgent());
            }
        }
        for (int i = 0; i < 30; i++) {
            BrowserHeader candidate = BrowserHeader.random();
            if (!used.contains(candidate.getUserAgent())) {
                return candidate;
            }
        }
        return BrowserHeader.random();
    }

    /** 平台级 key（登录脚本、平台 Cookie 池共用的那张脸），例如 DouYin */
    public static String platformKey(String platform) {
        return platform;
    }

    /** 取平台级身份；登录流程调用它，保证多次登录沿用同一个 UA */
    public static BrowserHeader platformHeader(String platform) {
        return getOrCreate(platform);
    }

    /** 显式绑定一个 key 的身份（登录成功后把这次用的脸记到平台级，让池里 Cookie 的指纹能延续） */
    public static void bind(String key, BrowserHeader header) {
        if (StrUtil.isBlank(key) || header == null) {
            return;
        }
        load();
        CACHE.put(key, header);
        save();
    }

    /** 只读查看，不存在返回 null（不建、不落盘）；别名 key 返回平台级那张 */
    public static BrowserHeader peek(String key) {
        if (StrUtil.isBlank(key)) {
            return null;
        }
        load();
        String k = key.trim();
        String platform = aliasOf(k);
        if (platform != null && !platform.equals(k)) {
            return CACHE.get(platform);
        }
        return CACHE.get(k);
    }

    /**
     * 这个 key 属于哪个平台（例如 {@code DouYin-ws-123} → {@code DouYin}）。
     * 游客上下文（{@code GuestDouYin-…}）和未登记前缀的 key 返回 null，避免游客身份继承登录脸。
     */
    private static String aliasOf(String key) {
        try {
            CookiePlatform platform = CookiePlatform.ofKey(key);
            return platform == null ? null : platform.getFilePrefix();
        } catch (Throwable e) {
            return null;
        }
    }

    private static void load() {
        if (loaded) {
            return;
        }
        synchronized (BrowserHeaderStore.class) {
            if (loaded) {
                return;
            }
            loaded = true;
            if (!Files.isRegularFile(FILE)) {
                return;
            }
            try {
                String json = new String(Files.readAllBytes(FILE), StandardCharsets.UTF_8).trim();
                if (parse(json)) {
                    // 文件里有已经作废的别名条目，顺手重写一遍让文件收敛
                    save();
                }
            } catch (IOException e) {
                log.warn("读取浏览器身份文件失败：{}", e.getMessage());
            }
        }
    }

    /**
     * 极简 JSON：{"key":"UA", ...}。UA 里没有引号，只需要处理反斜杠和双引号的转义
     *
     * @return true 表示读到并丢弃了作废的别名条目，调用方应重写文件
     */
    private static boolean parse(String json) {
        if (StrUtil.isBlank(json) || json.length() < 4) {
            return false;
        }
        boolean dropped = false;
        String body = json.trim();
        if (body.startsWith("{")) {
            body = body.substring(1);
        }
        if (body.endsWith("}")) {
            body = body.substring(0, body.length() - 1);
        }
        for (String pair : body.split(",(?=\\s*\")")) {
            int idx = pair.indexOf("\":\"");
            if (idx < 0) {
                continue;
            }
            String key = unescape(pair.substring(pair.indexOf('"') + 1, idx));
            String ua = unescape(pair.substring(idx + 3, pair.lastIndexOf('"')));
            if (StrUtil.isBlank(key) || StrUtil.isBlank(ua)) {
                continue;
            }
            // 老版本把平台别名 key（DouYin-ws-*、DouYin-data-*）也存了一份，现在只认平台级，读到就丢掉；
            // 平台级 key 本身（DouYin）要保留
            String alias = aliasOf(key);
            if (alias != null && !alias.equals(key.trim())) {
                dropped = true;
                continue;
            }
            CACHE.put(key, BrowserHeader.of(ua));
        }
        return dropped;
    }

    private static void save() {
        synchronized (WRITE_LOCK) {
            try {
                Path dir = FILE.getParent();
                if (dir != null) {
                    Files.createDirectories(dir);
                }
                Map<String, String> snapshot = new LinkedHashMap<>();
                for (Map.Entry<String, BrowserHeader> entry : CACHE.entrySet()) {
                    snapshot.put(entry.getKey(), entry.getValue().getUserAgent());
                }
                StringBuilder sb = new StringBuilder("{");
                boolean first = true;
                for (Map.Entry<String, String> entry : snapshot.entrySet()) {
                    if (!first) {
                        sb.append(",");
                    }
                    first = false;
                    sb.append("\"").append(escape(entry.getKey())).append("\":\"")
                            .append(escape(entry.getValue())).append("\"");
                }
                sb.append("}");
                Path tmp = FILE.resolveSibling(FILE.getFileName() + ".tmp");
                Files.write(tmp, sb.toString().getBytes(StandardCharsets.UTF_8));
                Files.move(tmp, FILE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                log.warn("保存浏览器身份文件失败：{}", e.getMessage());
            }
        }
    }

    private static String escape(String text) {
        return text.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String unescape(String text) {
        return text.replace("\\\"", "\"").replace("\\\\", "\\");
    }

    /** 当前记录了哪些身份，供 JMX/日志排查 */
    public static String summary() {
        load();
        return CACHE.size() + " 条：" + CACHE.toString();
    }
}
