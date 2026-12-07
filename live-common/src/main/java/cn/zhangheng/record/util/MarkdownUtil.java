package cn.zhangheng.record.util;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 轻量 Markdown 转 HTML，专供邮件通知使用。
 *
 * <p>告警正文只用到标题、加粗、链接、无序列表、分隔线等少量语法，
 * 这里不引入额外的 Markdown 依赖，避免为了一封通知增加整包体积。
 * 输出全部使用内联样式，兼容常见邮箱客户端对 &lt;style&gt; 的裁剪。</p>
 */
public final class MarkdownUtil {

    private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+(.*)$");
    private static final Pattern HORIZONTAL_RULE = Pattern.compile("^\\s*([-*_])\\1{2,}\\s*$");
    private static final Pattern UNORDERED_LIST = Pattern.compile("^[-*+]\\s+(.*)$");
    private static final Pattern ORDERED_LIST = Pattern.compile("^\\d+[.)]\\s+(.*)$");
    private static final Pattern QUOTE = Pattern.compile("^>\\s?(.*)$");
    private static final Pattern LINK = Pattern.compile("\\[([^\\]]+)\\]\\(([^)]+)\\)");
    private static final Pattern CODE = Pattern.compile("`([^`]+)`");
    private static final Pattern BOLD = Pattern.compile("\\*\\*(.+?)\\*\\*");
    private static final Pattern BOLD_UNDERSCORE = Pattern.compile("__(.+?)__");
    private static final Pattern STRIKE = Pattern.compile("~~(.+?)~~");
    private static final Pattern ITALIC = Pattern.compile("(?<!\\*)\\*([^*\\n]+)\\*(?!\\*)");

    private static final String FONT = "-apple-system,BlinkMacSystemFont,'Segoe UI','Microsoft YaHei',Arial,sans-serif";
    private static final String LINK_STYLE = "color:#0969da;text-decoration:none;word-break:break-all;";
    private static final String CODE_STYLE = "padding:1px 5px;border-radius:4px;background:#f0f3f6;"
            + "font-family:Consolas,Monaco,monospace;font-size:13px;";

    private MarkdownUtil() {
    }

    /**
     * 把告警/通知里的轻量 Markdown 渲染成一封完整 HTML 邮件。
     */
    public static String toEmailHtml(String markdown) {
        String body = renderBody(markdown == null ? "" : markdown);
        return "<!DOCTYPE html><html><head><meta charset=\"UTF-8\">"
                + "<meta name=\"color-scheme\" content=\"light\"></head>"
                + "<body style=\"margin:0;padding:0;background:#f5f7fa;\">"
                + "<div style=\"max-width:680px;margin:0 auto;padding:24px 12px;\">"
                + "<div style=\"border:1px solid #d8dee4;border-top:4px solid #2f81f7;"
                + "border-radius:10px;padding:22px 24px;background:#ffffff;"
                + "font-family:" + FONT + ";font-size:15px;line-height:1.75;color:#1f2328;"
                + "word-break:break-word;\">"
                + body
                + "</div></div></body></html>";
    }

    private static String renderBody(String markdown) {
        String normalized = markdown.replace("\r\n", "\n")
                .replace('\r', '\n')
                .replace("\t", "");
        String[] lines = normalized.split("\n", -1);
        StringBuilder html = new StringBuilder();
        String listTag = null;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) {
                listTag = closeList(html, listTag);
                html.append("<div style=\"height:8px;line-height:8px;\"></div>");
                continue;
            }

            Matcher heading = HEADING.matcher(line);
            if (heading.matches()) {
                listTag = closeList(html, listTag);
                int level = heading.group(1).length();
                html.append("<h").append(level)
                        .append(" style=\"margin:14px 0 8px;font-size:")
                        .append(level == 1 ? 22 : level == 2 ? 19 : 16)
                        .append("px;line-height:1.4;color:#1f2328;\">")
                        .append(renderInline(heading.group(2)))
                        .append("</h").append(level).append(">");
                continue;
            }

            if (HORIZONTAL_RULE.matcher(line).matches()) {
                listTag = closeList(html, listTag);
                html.append("<hr style=\"border:none;border-top:1px solid #d0d7de;margin:14px 0;\">");
                continue;
            }

            Matcher quote = QUOTE.matcher(line);
            if (quote.matches()) {
                listTag = closeList(html, listTag);
                html.append("<blockquote style=\"margin:8px 0;padding:6px 12px;"
                        + "border-left:3px solid #d0d7de;color:#57606a;background:#f6f8fa;\">")
                        .append(renderInline(quote.group(1)))
                        .append("</blockquote>");
                continue;
            }

            Matcher unordered = UNORDERED_LIST.matcher(line);
            if (unordered.matches()) {
                if (!"ul".equals(listTag)) {
                    listTag = closeList(html, listTag);
                    html.append("<ul style=\"margin:6px 0;padding-left:22px;\">");
                    listTag = "ul";
                }
                html.append("<li style=\"margin:3px 0;\">")
                        .append(renderInline(unordered.group(1)))
                        .append("</li>");
                continue;
            }

            Matcher ordered = ORDERED_LIST.matcher(line);
            if (ordered.matches()) {
                if (!"ol".equals(listTag)) {
                    listTag = closeList(html, listTag);
                    html.append("<ol style=\"margin:6px 0;padding-left:22px;\">");
                    listTag = "ol";
                }
                html.append("<li style=\"margin:3px 0;\">")
                        .append(renderInline(ordered.group(1)))
                        .append("</li>");
                continue;
            }

            listTag = closeList(html, listTag);
            html.append("<div style=\"margin:4px 0;\">")
                    .append(renderInline(line))
                    .append("</div>");
        }
        closeList(html, listTag);
        return html.toString();
    }

    private static String closeList(StringBuilder html, String listTag) {
        if ("ul".equals(listTag)) {
            html.append("</ul>");
        } else if ("ol".equals(listTag)) {
            html.append("</ol>");
        }
        return null;
    }

    /**
     * 行内语法：先转义 HTML，再按 code → link → 加粗/删除线/斜体 的顺序替换，
     * 避免链接地址里的 &amp; 或尖括号破坏邮件结构。
     */
    private static String renderInline(String text) {
        String html = escapeHtml(text);
        List<String> codes = new ArrayList<>();
        Matcher codeMatcher = CODE.matcher(html);
        StringBuffer withCodeTokens = new StringBuffer();
        while (codeMatcher.find()) {
            String token = "\u0001CODE" + codes.size() + "\u0001";
            codes.add("<code style=\"" + CODE_STYLE + "\">" + codeMatcher.group(1) + "</code>");
            codeMatcher.appendReplacement(withCodeTokens, Matcher.quoteReplacement(token));
        }
        codeMatcher.appendTail(withCodeTokens);
        html = withCodeTokens.toString();

        html = replaceLinks(html);
        html = BOLD.matcher(html).replaceAll("<strong>$1</strong>");
        html = BOLD_UNDERSCORE.matcher(html).replaceAll("<strong>$1</strong>");
        html = STRIKE.matcher(html).replaceAll("<del>$1</del>");
        html = ITALIC.matcher(html).replaceAll("<em>$1</em>");
        for (int i = 0; i < codes.size(); i++) {
            html = html.replace("\u0001CODE" + i + "\u0001", codes.get(i));
        }
        return html;
    }

    private static String replaceLinks(String html) {
        Matcher matcher = LINK.matcher(html);
        StringBuffer out = new StringBuffer();
        while (matcher.find()) {
            String label = matcher.group(1);
            String url = matcher.group(2).trim();
            String replacement;
            if (isSafeUrl(url)) {
                replacement = "<a href=\"" + url + "\" style=\"" + LINK_STYLE + "\">" + label + "</a>";
            } else {
                replacement = label + " (" + url + ")";
            }
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static boolean isSafeUrl(String url) {
        String lower = url.toLowerCase();
        return lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("mailto:");
    }

    private static String escapeHtml(String text) {
        return text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }
}
