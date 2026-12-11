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
import java.util.LinkedHashMap;
import java.util.Map;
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
     * 取这个 key 的身份，没有就继承平台级身份，再没有才新建并落盘
     */
    public static BrowserHeader getOrCreate(String key) {
        String k = StrUtil.isBlank(key) ? "default" : key;
        BrowserHeader header = CACHE.get(k);
        if (header != null) {
            return header;
        }
        load();
        header = CACHE.get(k);
        if (header != null) {
            return header;
        }
        synchronized (BrowserHeaderStore.class) {
            header = CACHE.get(k);
            if (header != null) {
                return header;
            }
            String platformKey = aliasOf(k);
            if (platformKey != null) {
                header = CACHE.get(platformKey);
            }
            if (header == null) {
                header = BrowserHeader.random();
            }
            CACHE.put(k, header);
            save();
            return header;
        }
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

    /** 只读查看，不存在返回 null（不建、不落盘） */
    public static BrowserHeader peek(String key) {
        if (StrUtil.isBlank(key)) {
            return null;
        }
        load();
        return CACHE.get(key);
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
                parse(json);
            } catch (IOException e) {
                log.warn("读取浏览器身份文件失败：{}", e.getMessage());
            }
        }
    }

    /**
     * 极简 JSON：{"key":"UA", ...}。UA 里没有引号，只需要处理反斜杠和双引号的转义
     */
    private static void parse(String json) {
        if (StrUtil.isBlank(json) || json.length() < 4) {
            return;
        }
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
            if (StrUtil.isNotBlank(key) && StrUtil.isNotBlank(ua)) {
                CACHE.put(key, BrowserHeader.of(ua));
            }
        }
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
