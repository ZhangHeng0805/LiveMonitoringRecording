package cn.zhangheng.lmr.http_server.handler;

import cn.hutool.core.util.StrUtil;
import cn.zhangheng.record.bean.Room;
import cn.zhangheng.record.http_server.annotation.OperationLog;
import cn.zhangheng.record.http_server.router.AnnotationHandler;
import cn.zhangheng.record.http_server.router.AuthPolicy;
import cn.zhangheng.record.http_server.router.Endpoint;
import cn.zhangheng.record.http_server.router.RequestContext;
import cn.zhangheng.record.util.RoomUtils;
import cn.zhangheng.lmr.FileModeMain;
import cn.zhangheng.lmr.bean.RoomFileModel;
import cn.zhangheng.lmr.http_server.util.AuthResolvers;
import cn.zhangheng.lmr.http_server.util.CheckUtils;
import cn.zhangheng.lmr.util.FilePageUtils;
import cn.zhangheng.lmr.util.MonitorLogParser;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.zhangheng.bean.Message;
import com.zhangheng.file.FiletypeUtil;
import com.zhangheng.util.ThrowableUtil;
import lombok.extern.slf4j.Slf4j;

import java.io.*;
import java.net.URLEncoder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static cn.zhangheng.record.http_server.util.HandlerUtils.getClientIP;
import static cn.zhangheng.record.http_server.util.HandlerUtils.parseQuery;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/05/31 星期日 19:17
 * @version: 1.0
 * @description:
 */
@Slf4j
public class FileResourcesHandler extends AnnotationHandler {

    public FileResourcesHandler(String prefix) {
        super(prefix, AuthResolvers.defaults());
    }

    /**
     * 录制文件浏览/下载（普通口令可用，但只能看到监听统计日志）：
     * <ul>
     *     <li>普通口令：目录正常展开，文件只返回 ***监听.log，可直接看统计图；</li>
     *     <li>操作秘钥（秘钥令牌）：完整文件列表，可下载/播放录制视频。</li>
     * </ul>
     * 文件路径只允许落在该房间录制根目录内，见 {@link #resolveWithinBase}。
     */
    @OperationLog(value = "浏览/下载录制文件", module = "文件资源")
    @Endpoint(value = "/", auth = AuthPolicy.NORMAL)
    public void fileResource(RequestContext ctx) throws IOException {
        HttpExchange httpExchange = ctx.exchange();
        Map<String, String> query = ctx.query();
        Message<Object> message = ctx.message();
        RoomFileModel model = checkRoomKey(query, message);
        if (model != null) {
            // 本次请求是否已到秘钥级：决定文件可见范围与能否下载
            boolean secretLevel = CheckUtils.authLevel(httpExchange) >= CheckUtils.LEVEL_SECRET;
            String path = query.getOrDefault("path", "./");
            Room room = model.getMain().getRoom();
            String basePathStr = RoomUtils.getBasePathStr(room);
            Path basePath = Paths.get(basePathStr).toAbsolutePath().normalize();
            Path targetPath = resolveWithinBase(basePath, path);
            if (targetPath == null) {
                message.setCode(1);
                message.setTitle("路径不合法！");
                message.setMessage("只能访问当前房间录制目录内的文件：" + path);
            } else if (Files.exists(targetPath)) {
                if (Files.isDirectory(targetPath)) {
                    try {
                        // 普通口令只放行目录与监听统计日志，视频等其它文件对普通口令隐藏
                        Predicate<FilePageUtils.FileResult> filePredicate = secretLevel ? null
                                : r -> "folder".equals(r.getType()) || isStatLog(r.getName());
                        int pageNum = Integer.parseInt(query.getOrDefault("pageNum", "1"));
                        int pageSize = Integer.parseInt(query.getOrDefault("pageSize", "50"));
                        // 返回给前端的 path 相对房间录制根目录计算（前端会原样回传）
                        FilePageUtils.FilePageResult filePageResult = FilePageUtils.getFilePage(
                                basePath, targetPath, pageNum, pageSize, filePredicate);
                        message.setData(filePageResult);
                    } catch (Exception e) {
                        message.setCode(1);
                        message.setTitle(ThrowableUtil.getAllCauseMessage(e));
                        message.setMessage(ThrowableUtil.toString(e));
                    }
                } else if (!secretLevel && !isStatLog(targetPath.getFileName().toString())) {
                    // 列表里已经藏起来了，这里再兜一次直接拼路径访问
                    message.setCode(1);
                    message.setTitle("需要操作秘钥");
                    message.setMessage("普通口令只能查看监听统计，下载/播放录制文件需要操作秘钥（设备标识 ID）");
                } else {
                    // 视频播放会产生大量 Range 分片；只记录“首次文件请求”（无 Range 或从 0 开始），
                    // 后续分片不再写操作日志，避免把审计日志淹没。
                    if (!isFirstFileRequest(httpExchange)) {
                        ctx.skipOperationLog();
                    }
                    responseFile(httpExchange, targetPath.toFile());
                    return;
                }
            } else {
                message.setCode(1);
                message.setTitle("路径不存在！");
                message.setMessage(targetPath + "路径不存在");
            }
        }
        responseJson(httpExchange, message);
    }

    /** 普通口令可读的监听统计日志（MonitorLogParser 只解析这类文件） */
    private static boolean isStatLog(String fileName) {
        return fileName != null && fileName.toLowerCase().endsWith("监听.log");
    }

    /**
     * 监听日志统计：解析目录里的 ***监听.log，返回时间序列给前端画统计图。
     * path 可以是日期目录，也可以直接指向某个 .log 文件。
     * 普通口令即可查看（统计图表对所有持普通口令的访客开放）。
     */
    @Endpoint(value = "/stats", auth = AuthPolicy.NORMAL)
    public void stats(RequestContext ctx) throws IOException {
        Map<String, String> query = ctx.query();
        Message<Object> message = ctx.message();
        RoomFileModel model = checkRoomKey(query, message);
        if (model == null) {
            return;
        }
        String path = query.getOrDefault("path", "./");
        Room room = model.getMain().getRoom();
        Path targetPath = resolveWithinBase(Paths.get(RoomUtils.getBasePathStr(room)).toAbsolutePath().normalize(), path);
        if (targetPath == null) {
            message.setCode(1);
            message.setTitle("路径不合法！");
            message.setMessage("只能访问当前房间录制目录内的日志：" + path);
            return;
        }
        if (!Files.exists(targetPath)) {
            message.setCode(1);
            message.setMessage("路径不存在！" + targetPath);
            return;
        }
        // 只允许解析监听日志：普通口令也能调这个接口，不能让它去逐行读录像文件（既泄露又拖垮磁盘）
        if (Files.isRegularFile(targetPath) && !isStatLog(targetPath.getFileName().toString())) {
            message.setCode(1);
            message.setTitle("只支持监听日志");
            message.setMessage("统计接口只解析 ***监听.log 文件：" + path);
            return;
        }
        try {
            MonitorLogParser.Result result = Files.isDirectory(targetPath)
                    ? MonitorLogParser.parseDir(targetPath)
                    : MonitorLogParser.parseFile(targetPath);
            message.setData(result);
            if (result.getSeries() == null || result.getSeries().isEmpty()) {
                message.setCode(1);
                message.setTitle("暂无可统计的日志");
                message.setMessage("该目录下没有找到可解析的 ***监听.log 统计记录");
            } else {
                message.setMessage("解析日志 " + result.getFiles().size() + " 个，统计点 " + result.getSeries().size() + " 条");
            }
        } catch (Exception e) {
            message.setCode(1);
            message.setTitle("日志解析失败");
            message.setMessage(ThrowableUtil.getAllCauseMessage(e));
        }
    }

    // 限速：字节/毫秒，0=不限速，例如 100 代表 100KB/s
    private static final long LIMIT_BYTE_PER_MS = 0;
    //RFC 1123 线程安全格式化器；SimpleDateFormat 非线程安全，多线程响应下会解析错乱
    private static final DateTimeFormatter GMT_DATE_FORMAT =
            DateTimeFormatter.RFC_1123_DATE_TIME.withLocale(Locale.US).withZone(ZoneOffset.UTC);
    private static final int BUFFER_SIZE = 1024 * 8; //缓冲区，优化大文件IO

    /**
     * 是否为文件的首次请求：
     * 1. 无 Range（直接打开/下载/304 缓存协商）；
     * 2. 有 Range，但只请求单段且起点为 0（播放器首次拉流）。
     * 其余 Range 分片、断点续传、多段 Range 都跳过操作日志。
     */
    private static boolean isFirstFileRequest(HttpExchange exchange) {
        Headers headers = exchange.getRequestHeaders();
        String range = headers.getFirst("Range");
        if (StrUtil.isBlank(range)) {
            return true;
        }
        if (!range.startsWith("bytes=")) {
            return false;
        }
        String spec = range.substring(6).trim();
        if (spec.contains(",")) {
            // 多段 Range 当前实现会退回全量响应，不当作首次请求，避免一次播放记多条
            return false;
        }
        int dash = spec.indexOf('-');
        if (dash <= 0) {
            // suffix range（bytes=-500）请求的是文件尾部
            return false;
        }
        try {
            return Long.parseLong(spec.substring(0, dash).trim()) == 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    public void responseFile(HttpExchange httpExchange, File file) throws IOException {
        Path filePath = file.toPath();
        Headers reqHeaders = httpExchange.getRequestHeaders();
        Headers respHeaders = httpExchange.getResponseHeaders();
        String ua = reqHeaders.getFirst("User-Agent");
        log.debug("{} 文件请求[{}]:{}", getClientIP(httpExchange), filePath, ua);

        if (!file.exists() || file.isDirectory()) {
            //交换对象由 MyHandler.handle() 的 finally 统一关闭，此处不再重复 close
            httpExchange.sendResponseHeaders(404, -1);
            return;
        }

        long totalSize = file.length();
        BasicFileAttributes attr = Files.readAttributes(filePath, BasicFileAttributes.class);
        long lastModifyTime = attr.lastModifiedTime().toMillis();
        String lastModifyGMT = GMT_DATE_FORMAT.format(Instant.ofEpochMilli(lastModifyTime));
        String etag = "\"" + totalSize + "-" + lastModifyTime + "\"";

        // 协商缓存：304 无需返回文件
        String ifModifiedSince = reqHeaders.getFirst("If-Modified-Since");
        String ifNoneMatch = reqHeaders.getFirst("If-None-Match");
        boolean cacheHit = false;
        if (StrUtil.isNotBlank(ifNoneMatch) && ifNoneMatch.equals(etag)) {
            cacheHit = true;
        } else if (StrUtil.isNotBlank(ifModifiedSince)) {
            try {
                //HTTP 日期只精确到秒，按秒比较，避免毫秒误差让 304 失效
                long reqSecond = ZonedDateTime.parse(ifModifiedSince, GMT_DATE_FORMAT).toInstant().getEpochSecond();
                if (reqSecond >= lastModifyTime / 1000) {
                    cacheHit = true;
                }
            } catch (Exception ignored) {
            }
        }
        if (cacheHit) {
            respHeaders.set("ETag", etag);
            respHeaders.set("Last-Modified", lastModifyGMT);
            respHeaders.set("Cache-Control", "public, max-age=86400");
            httpExchange.sendResponseHeaders(304, -1);
            return;
        }

        // 基础跨域
//        respHeaders.set("Access-Control-Allow-Origin", "*");
        respHeaders.set("ETag", etag);
        respHeaders.set("Last-Modified", lastModifyGMT);
        // 静态资源缓存1天，大文件减少重复请求
        respHeaders.set("Cache-Control", "public, max-age=86400");

        String fileName = file.getName();
        String fileContentType = FiletypeUtil.getFileContentType(fileName);
        // Content-Type
        if (fileContentType.startsWith("video/") || fileContentType.startsWith("audio/") || fileContentType.startsWith("image/")) {
            respHeaders.set("Content-Type", fileContentType);
        } else {
            respHeaders.set("Content-Type", fileContentType + "; charset=utf-8");
        }

        // 下载/在线预览标记
        String encodedFileName = URLEncoder.encode(fileName, charset.name()).replace("+", "%20");
        String dis = "application/octet-stream".equals(fileContentType) ? "attachment" : "inline";
        respHeaders.set("Content-Disposition", dis + "; filename*=UTF-8''" + encodedFileName);

        // ========== 核心：处理 Range 分片请求，支持视频拖拽 ==========
        String rangeHeader = reqHeaders.getFirst("Range");
        long start = 0;
        long end = totalSize - 1;
        boolean isRangeRequest = false;
        if (StrUtil.isNotBlank(rangeHeader) && rangeHeader.startsWith("bytes=")) {
            try {
                String rangeVal = rangeHeader.substring(6).trim();
                // 多段 Range 暂不支持，按全量返回
                if (rangeVal.contains(",")) throw new IllegalArgumentException("不支持多段Range");
                String[] parts = rangeVal.split("-", -1);
                if (parts.length > 1 && StrUtil.isBlank(parts[0]) && StrUtil.isNotBlank(parts[1])) {
                    // 后缀范围：bytes=-500 表示最后 500 字节
                    long suffixLen = Long.parseLong(parts[1].trim());
                    start = Math.max(0, totalSize - suffixLen);
                } else if (StrUtil.isNotBlank(parts[0])) {
                    start = Long.parseLong(parts[0].trim());
                    if (parts.length > 1 && StrUtil.isNotBlank(parts[1])) {
                        end = Long.parseLong(parts[1].trim());
                    }
                } else {
                    throw new IllegalArgumentException("Range格式不合法");
                }
                // 边界校验
                if (start > totalSize - 1) {
                    // 范围超出文件，返回416
                    httpExchange.sendResponseHeaders(416, -1);
                    return;
                }
                end = Math.min(end, totalSize - 1);
                isRangeRequest = true;
            } catch (Exception e) {
                // range格式错误，正常全量返回
                isRangeRequest = false;
                start = 0;
                end = totalSize - 1;
            }
        }

        long contentLength = end - start + 1;
        if (isRangeRequest) {
            respHeaders.set("Accept-Ranges", "bytes");
            respHeaders.set("Content-Range", String.format("bytes %d-%d/%d", start, end, totalSize));
            httpExchange.sendResponseHeaders(206, contentLength); // 分片响应码206
        } else {
            respHeaders.set("Accept-Ranges", "bytes");
            httpExchange.sendResponseHeaders(200, totalSize); // 全量200
        }

        // 分片读取输出，不会一次性加载整个文件
        // 客户端拖拽进度条/暂停/关闭连接导致的 IOException 属正常现象，不按错误上报
        try (RandomAccessFile raf = new RandomAccessFile(filePath.toFile(), "r")) {
            raf.seek(start);
            copyWithLimit(raf, httpExchange.getResponseBody(), start, end);
        } catch (IOException e) {
            if (httpExchange.getResponseCode() == -1) throw e;
            log.debug("{} 下载中断{}[{}-{}]:{}", getClientIP(httpExchange), filePath, start, end, e.getMessage());
        }

    }

    /**
     * 带限速的拷贝
     */
    private void copyWithLimit(RandomAccessFile raf, OutputStream out, long start, long end) throws IOException {
        byte[] buf = new byte[BUFFER_SIZE];
        long remaining = end - start + 1;
        int readLen;
        long lastTs = System.currentTimeMillis();
        while (remaining > 0) {
            int toRead = (int) Math.min(buf.length, remaining);
            readLen = raf.read(buf, 0, toRead);
            if (readLen == -1) break;
            out.write(buf, 0, readLen);
            remaining -= readLen;

            // 限速逻辑
            if (LIMIT_BYTE_PER_MS > 0) {
                long now = System.currentTimeMillis();
                long cost = now - lastTs;
                long expectCost = readLen / LIMIT_BYTE_PER_MS;
                if (expectCost > cost) {
                    try {
                        TimeUnit.MILLISECONDS.sleep(expectCost - cost);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                lastTs = System.currentTimeMillis();
            }
        }
    }


    /**
     * 把前端传入的相对路径解析到房间录制根目录内。
     * 任何逃出根目录的写法（../、绝对路径、符号链接指向外部）都返回 null，
     * 避免普通令牌 + path 参数读取或遍历机器上的任意文件。
     *
     * @param base 已 normalize 的绝对根目录
     * @param path 前端传入的相对路径
     * @return 归一化后的目标路径；越界返回 null
     */
    private Path resolveWithinBase(Path base, String path) {
        try {
            String relative = (path == null || path.trim().isEmpty()) ? "./" : path.trim();
            // "/"、"\"" 开头的路径在 Windows 上会被当成“当前盘根目录”，必须显式拒绝
            if (relative.startsWith("/") || relative.startsWith("\\")) {
                return null;
            }
            Path target = base.resolve(relative).normalize();
            if (!target.startsWith(base)) {
                return null;
            }
            if (Files.exists(target)) {
                // 跟随符号链接后再校验一次，防止链接指向根目录之外；
                // 返回值仍用未解链接的 target，保证前端拿到的相对 path 与列表一致
                Path realBase = base.toRealPath();
                Path realTarget = target.toRealPath();
                if (!realTarget.startsWith(realBase)) {
                    return null;
                }
            }
            return target;
        } catch (Exception e) {
            log.warn("解析录制文件路径失败：base={}, path={}, err={}", base, path, ThrowableUtil.getAllCauseMessage(e));
            return null;
        }
    }

    private RoomFileModel checkRoomKey(Map<String, String> query, Message msg) {
        String key = query.get("key");
        if (StrUtil.isBlank(key)) {
            msg.setCode(1);
            msg.setMessage("直播间标识不能为空！");
            return null;
        }
        RoomFileModel model = FileModeMain.getModelById(key);
        if (model == null) {
            msg.setCode(1);
            msg.setMessage("直播间标识[" + key + "]不存在！");
            return null;
        }
        return model;
    }

}
