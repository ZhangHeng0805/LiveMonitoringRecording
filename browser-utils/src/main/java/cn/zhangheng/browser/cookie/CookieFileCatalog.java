package cn.zhangheng.browser.cookie;

import cn.hutool.core.util.StrUtil;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 已保存 Cookie 文件清单：给房间设置里的「选择已登录 Cookie」下拉用。
 * <p>
 * 只读 {@code cookie/} 目录，<b>不返回 Cookie 正文</b>，只给文件路径、账号标识、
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
     * @return 每项含 file/name/latest/account/login/length/updatedAt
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
        try (DirectoryStream<Path> stream =
                     Files.newDirectoryStream(dir, prefix + "*" + CookieJar.COOKIE_SUFFIX)) {
            for (Path path : stream) {
                Map<String, Object> item = describe(path, platform);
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
        return out;
    }

    /**
     * 单个文件的描述；文件读不出来（被占用/损坏）时返回 null，不让一个坏文件拖垮整个列表。
     */
    private static Map<String, Object> describe(Path path, CookiePlatform platform) {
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
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("file", CookieJar.COOKIE_DIR + "/" + name);
            item.put("name", name);
            item.put("latest", name.equals(platform.getFilePrefix() + CookieJar.COOKIE_SUFFIX));
            // 账号标识可能取自 sessionid 这类登录凭据，只给掩码，避免面板把可用令牌的一部分显示出来
            item.put("account", mask(platform.accountId(content)));
            item.put("login", platform.hasLoginMark(content));
            item.put("length", content.length());
            item.put("updatedAt", time == null ? 0L : time.toMillis());
            return item;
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
