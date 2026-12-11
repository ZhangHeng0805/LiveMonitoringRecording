package cn.zhangheng.kuaishou.util;

import javax.script.ScriptEngine;
import javax.script.ScriptEngineManager;
import javax.script.ScriptException;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/08/28 星期四 17:43
 * @version: 1.0
 * @description: 从快手页面 HTML 中提取 window.__INITIAL_STATE__ 对应的 JSON。
 */
public final class InitialStateExtractor {
    private static final String INITIAL_STATE = "window.__INITIAL_STATE__";

    private InitialStateExtractor() {
    }

    /**
     * 提取 window.__INITIAL_STATE__ 对象。
     *
     * <p>不再用 {@code \{[^;]+\}} 正则：快手页面里有内联脚本、URL、描述文案，
     * JSON 字符串内部一旦出现分号，正则会提前截断，解析直接失败。这里改成
     * 从第一个左花括号开始做括号配对，并跳过字符串里的转义与括号。</p>
     *
     * @param html 页面 HTML
     * @return JSON 文本；页面里没有 initialState（例如被风控返回了精简页）时返回 null
     */
    public static String extractInitialState(String html) {
        if (html == null || html.isEmpty()) {
            return null;
        }
        int index = html.indexOf(INITIAL_STATE);
        if (index < 0) {
            return null;
        }
        int length = html.length();
        int pos = index + INITIAL_STATE.length();
        // 跳过 __INITIAL_STATE__ 与 = 之间的空白，且避免把 == 当成赋值
        while (pos < length && Character.isWhitespace(html.charAt(pos))) {
            pos++;
        }
        if (pos >= length || html.charAt(pos) != '=') {
            return null;
        }
        pos++;
        while (pos < length && Character.isWhitespace(html.charAt(pos))) {
            pos++;
        }
        if (pos >= length || html.charAt(pos) != '{') {
            // JSON.parse("...") 之类的写法不在这里处理，交给调用方按“没有数据”兜底
            return null;
        }

        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = pos; i < length; i++) {
            char ch = html.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (ch == '\\') {
                    escaped = true;
                } else if (ch == '"') {
                    inString = false;
                }
                continue;
            }
            if (ch == '"') {
                inString = true;
            } else if (ch == '{') {
                depth++;
            } else if (ch == '}') {
                depth--;
                if (depth == 0) {
                    return html.substring(pos, i + 1);
                }
            }
        }
        return null;
    }

    /**
     * 从 INITIAL_STATE 中提取指定属性（支持 "user.name" 这种嵌套路径）。
     * 仅作为调试辅助，JDK8 的 Nashorn 可用；高版本 JDK 没有引擎时返回 null。
     */
    public static Object getAttributeFromInitialState(String initialStateJson, String attributePath)
            throws ScriptException {
        if (initialStateJson == null || initialStateJson.isEmpty() || attributePath == null) {
            return null;
        }
        ScriptEngineManager manager = new ScriptEngineManager();
        ScriptEngine engine = manager.getEngineByName("nashorn");
        if (engine == null) {
            return null;
        }
        engine.eval("var state = " + initialStateJson + ";");
        return engine.eval("state." + attributePath);
    }
}