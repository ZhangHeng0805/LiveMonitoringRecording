package cn.zhangheng.browser.cookie;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 已保存 Cookie 文件清单：给房间设置里的「选择已登录 Cookie」下拉用。
 * <p>
 * 只读 {@code cookie/} 目录，<b>不返回 Cookie 正文</b>，只给文件路径、昵称、账号标识（掩码）、
 * 是否是「最新一份」、是否还带登录态，避免面板把整串登录态灌到页面上。
 * 文件命名规则见 {@link CookieJar#writeFile(CookiePlatform, String, String)}：
 * {@code <Platform>.cookie} 永远是最新一份，{@code <Platform>-<账号>.cookie} 是账号快照。
 *
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/12/12 星期六
 * @version: 1.0
 * @description: Cookie 文件清单（面板选择用）
 */
public final class CookieFileCatalog {

    private CookieFileCatalog() {
    }

    /**
     * 列出某平台已保存的 Cookie 文件，最新一份排在最前。
     *
     * @param platform 平台，null 返回空列表
     * @return 每项含 file/name/nickname/latest/account/login/length/updatedAt
     */
    public static List<Map<String, Object>> list(CookiePlatform platform) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (platform == null) {
            return out;
        }
        Path dir = Paths.get(CookieJar.COOKIE_DIR);
        if (!Files.isDirectory(dir)) {
            return out;
        }
        String prefix = platform.getFilePrefix();
        // 同账号去重要用原文账号，展示只给掩码
        Map<String, String> rawAccountOf = new HashMap<>();
        try (DirectoryStream<Path> stream =
                     Files.newDirectoryStream(dir, prefix + "*" + CookieJar.COOKIE_SUFFIX)) {
            for (Path path : stream) {
                Map<String, Object> item = describe(path, platform, rawAccountOf);
                if (item != null) {
                    out.add(item);
                }
            }
        } catch (IOException e) {
            return out;
        }
        // 最新一份固定置顶，其余按修改时间倒序
        out.sort(Comparator
                .comparing((Map<String, Object> m) -> !Boolean.TRUE.equals(m.get("latest")))
                .thenComparing(m -> -((Long) m.get("updatedAt"))));
        // 同一账号只留一行：最新的（或修改时间最近的）那份，避免下拉里出现两行内容一致的选项
        List<Map<String, Object>> distinct = new ArrayList<>();
        Set<String> seenAccounts = new HashSet<>();
        for (Map<String, Object> item : out) {
            String rawAccount = rawAccountOf.get(String.valueOf(item.get("file")));
            if (StrUtil.isNotBlank(rawAccount) && !seenAccounts.add(rawAccount)) {
                continue;
            }
            distinct.add(item);
        }
        return distinct;
    }

    /**
     * 单个文件的描述；文件读不出来（被占用/损坏）时返回 null，不让一个坏文件拖垮整个列表。
     *
     * @param rawAccountOf 出参：文件 → 原文账号，供同账号去重
     */
    private static Map<String, Object> describe(Path path, CookiePlatform platform,
                                                Map<String, String> rawAccountOf) {
        try {
            if (!Files.isRegularFile(path)) {
                return null;
            }
            String name = path.getFileName().toString();
            // 前缀匹配会带上同前缀的其它文件（如 .tmp 已由后缀过滤掉），这里再挡一次非本平台命名
            if (!name.startsWith(platform.getFilePrefix())) {
                return null;
            }
            String content = new String(Files.readAllBytes(path), StandardCharsets.UTF_8).trim();
            if (StrUtil.isBlank(content)) {
                return null;
            }
            FileTime time = Files.getLastModifiedTime(path);
            String accountId = platform.accountId(content);
            String file = CookieJar.COOKIE_DIR + "/" + name;
            if (StrUtil.isNotBlank(accountId)) {
                rawAccountOf.put(file, accountId);
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("file", file);
            item.put("name", name);
            // 昵称：面板上认账号比认文件名直观
            item.put("nickname", nicknameOf(path, platform, name, accountId));
            item.put("latest", name.equals(platform.getFilePrefix() + CookieJar.COOKIE_SUFFIX));
            // 账号标识可能取自 sessionid 这类登录凭据，只给掩码，避免面板把可用令牌的一部分显示出来
            item.put("account", mask(accountId));
            item.put("login", platform.hasLoginMark(content));
            item.put("length", content.length());
            item.put("updatedAt", time == null ? 0L : time.toMillis());
            return item;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 昵称取三级兜底：同名元信息（新版本每个文件都写）→ 平台级元信息（账号对得上才用）
     * → 文件名里的 {@code <Platform>-<昵称>-<账号>.cookie} 老格式。
     */
    private static String nicknameOf(Path path, CookiePlatform platform, String name, String accountId) {
        String own = cleanNickname(readMetaField(CookieJar.metaPathOf(path), "user"), accountId);
        if (own != null) {
            return own;
        }
        Path platformMeta = Paths.get(CookieJar.COOKIE_DIR, platform.getFilePrefix() + ".json");
        String metaAccount = readMetaField(platformMeta, "account");
        if (StrUtil.isNotBlank(accountId) && accountId.equals(metaAccount)) {
            String fromMeta = cleanNickname(readMetaField(platformMeta, "user"), accountId);
            if (fromMeta != null) {
                return fromMeta;
            }
        }
        return nicknameFromName(name, platform.getFilePrefix(), accountId);
    }

    /** 文件名兜底：DouYin-星曦向荣-938587055.cookie → 星曦向荣 */
    private static String nicknameFromName(String name, String prefix, String accountId) {
        String body = name.startsWith(prefix) ? name.substring(prefix.length()) : name;
        if (body.startsWith("-")) {
            body = body.substring(1);
        }
        if (body.endsWith(CookieJar.COOKIE_SUFFIX)) {
            body = body.substring(0, body.length() - CookieJar.COOKIE_SUFFIX.length());
        }
        int idx = body.lastIndexOf('-');
        if (idx <= 0) {
            return null;
        }
        String tail = body.substring(idx + 1);
        // 尾部是账号 ID（或纯数字短 ID）才认为前面那段是昵称，避免把 A-B 昵称截半
        boolean looksLikeId = tail.matches("\\d{4,}") || (StrUtil.isNotBlank(accountId) && accountId.equals(tail));
        if (!looksLikeId) {
            return null;
        }
        return cleanNickname(body.substring(0, idx), accountId);
    }

    /**
     * 登录脚本取到的账号名常常是「昵称-ID」（星曦向荣-520318232），面板只要昵称；
     * 取不到真昵称时脚本会用 uid/纯数字占位，这类当成没有。
     */
    private static String cleanNickname(String raw, String accountId) {
        if (StrUtil.isBlank(raw)) {
            return null;
        }
        String text = raw.trim();
        if (StrUtil.isNotBlank(accountId)) {
            if (text.endsWith("-" + accountId)) {
                text = text.substring(0, text.length() - accountId.length() - 1);
            } else if (text.equals(accountId)) {
                text = "";
            }
        }
        int idx = text.lastIndexOf('-');
        if (idx > 0 && text.substring(idx + 1).matches("\\d{4,}")) {
            text = text.substring(0, idx);
        }
        text = text.trim();
        if (text.isEmpty() || "uid".equalsIgnoreCase(text) || text.matches("\\d+")) {
            return null;
        }
        return text;
    }

    /** 读元信息里的单个字段，文件不存在或格式坏了都返回 null */
    private static String readMetaField(Path metaFile, String field) {
        try {
            if (metaFile == null || !Files.isRegularFile(metaFile)) {
                return null;
            }
            String text = new String(Files.readAllBytes(metaFile), StandardCharsets.UTF_8).trim();
            if (StrUtil.isBlank(text)) {
                return null;
            }
            JSONObject json = JSONUtil.parseObj(text);
            return json.getStr(field);
        } catch (Exception e) {
            return null;
        }
    }

    /** 账号标识只留头尾几位；文件名里本来就带昵称/短 ID，够辨认了 */
    private static String mask(String value) {
        if (StrUtil.isBlank(value)) {
            return null;
        }
        String text = value.trim();
        if (text.length() <= 6) {
            return text.substring(0, Math.min(2, text.length())) + "***";
        }
        return text.substring(0, 4) + "***" + text.substring(text.length() - 3);
    }
}
