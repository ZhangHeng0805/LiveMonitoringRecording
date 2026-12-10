package cn.zhangheng.record.http_server.handle;

import cn.hutool.core.io.IoUtil;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.NoSuchFileException;
import java.util.Scanner;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/06/06 星期五 03:51
 * @version: 1.0
 * @description: 读取内部文本文件
 */
public class TextFileHandler extends MyHandler {

    private final String file;
    private final String contextType;


    public TextFileHandler(String file) {
        this(file, "text/plain");
    }

    public TextFileHandler(String file, String contextType) {
        this.contextType = contextType;
        this.file = file;
    }

    private String readText(String file) {
        // 构建包含视频URL的HTML响应
        try (InputStream inputStream = getClass().getClassLoader().getResourceAsStream(file)) {
            if (inputStream == null) {
                throw new IOException("无法找到 " + file + " 文件");
            }
            // 使用 Scanner 读取流内容
            try (Scanner scanner = new Scanner(inputStream, charset.name())) {
                return scanner.useDelimiter("\\A").next();
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    protected boolean filter(HttpExchange httpExchange) throws IOException {
        super.filter(httpExchange);
        String path = httpExchange.getRequestURI().getPath();
        if ("/favicon.ico".equals(path)) {
            try (InputStream is = getClass().getClassLoader().getResourceAsStream("img/favicon.ico")) {
                Headers responseHeaders = httpExchange.getResponseHeaders();
                responseHeaders.set("Content-Type", "application/octet-stream");
                if (is == null) {
                    throw new NoSuchFileException(path);
                }
                httpExchange.sendResponseHeaders(200, is.available());
                try (OutputStream os = httpExchange.getResponseBody()) {
                    IoUtil.copy(is, os);
                }
                return true;
            }
        }

        return true;
    }


    @Override
    public void request(HttpExchange t) throws IOException {
//        String clientIP = getClientIP(t);
//        log.debug("{} 请求[{}]:{}", clientIP, t.getRequestURI().getPath(), t.getRequestHeaders().getFirst("User-Agent"));
        t.getResponseHeaders().set("Content-Type", contextType + "; charset=" + charset.name());
        // 文本资源（html/js/css）不缓存，避免改版后浏览器仍加载旧脚本导致行为不一致
        t.getResponseHeaders().set("Cache-Control", "no-cache, no-store, must-revalidate");
        t.getResponseHeaders().set("Pragma", "no-cache");
        t.getResponseHeaders().set("Expires", "0");
        try (InputStream inputStream = getClass().getClassLoader().getResourceAsStream(file);
             OutputStream outputStream = t.getResponseBody()) {
            if (inputStream == null) {
                throw new NoSuchFileException(file);
            }
            t.sendResponseHeaders(200, inputStream.available());
            IoUtil.copy(inputStream, outputStream);
        }
    }
}
