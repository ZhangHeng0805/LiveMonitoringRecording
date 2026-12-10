package cn.zhangheng.lmr.util;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import cn.zhangheng.common.cache.CacheWithOnceLoadHelper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 访问日志存储：按天归档 + 追加写入 + 尾部读取 + 汇总统计。
 * <p>
 * 设计目标：
 * <ul>
 *     <li>活动文件仍然是 {@code logs/client-info.log}，一行一条 JSON，兼容原格式；</li>
 *     <li>跨天或超过大小阈值时把活动文件改名为 {@code client-info.yyyy-MM-dd.log}，避免无限增长；</li>
 *     <li>读取明细只从文件末尾倒读，不再把整个日志读进内存；</li>
 *     <li>汇总统计在服务端流式扫描，前端不再为 KPI/趋势加载全量日志。</li>
 * </ul>
 *
 * @author: ZhangHeng
 */
public class AccessLogStore {

    private static final Logger log = LoggerFactory.getLogger(AccessLogStore.class);

    private static final DateTimeFormatter DAY_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    /** 活动文件超过 20MB 就切一份，防止单文件过大 */
    private static final long MAX_ACTIVE_BYTES = 10L * 1024 * 1024;
    /** 历史日志保留 90 天 */
    private static final int MAX_HISTORY_DAYS = 90;
    /** 汇总缓存 5 秒，避免 30 秒轮询时重复全量扫描 */
    private static final long SUMMARY_CACHE_MS = 5_000L;
    /** 单次汇总加载的超时：日志攒满 90 天 × 10MB 时，全量扫一遍要十几秒 */
    private static final long SUMMARY_LOAD_TIMEOUT_MS = 30_000L;
    /** 接口侧等待上限，要略大于加载超时，否则明明扫得完却先被接口判超时 */
    private static final long SUMMARY_WAIT_TIMEOUT_MS = 35_000L;
    /** 汇总失败后的冷却时间：别让某个损坏文件把 CPU 反复占满 */
    private static final long SUMMARY_FAIL_COOL_DOWN_MS = 5_000L;
    /** 汇总缓存的唯一 key（全量汇总只有一份） */
    private static final String SUMMARY_KEY = "summary";
    /** 归档文件名里「前缀之后」的部分：.{yyyy-MM-dd} 或 -{yyyy-MM-dd}-N 这类，只认日期 + 可选序号 */
    private static final Pattern ARCHIVE_SUFFIX =
            Pattern.compile("^[.\\-_](\\d{4}-\\d{2}-\\d{2})(?:[.\\-_]\\d+)?$");

    private final Path activePath;
    private final Path dir;
    private final Object lock = new Object();
    /**
     * 归档命名与识别都从活动文件名推导，避免写死 client-info：
     * 活动文件 access.log → 归档 access.2026-12-04.log，识别也按 access 前缀匹配。
     */
    private final String baseName;
    private final String activeName;
    private final String archiveGlob;

    private BufferedWriter writer;
    private LocalDate writerDay;
    private long appendCount;
    /**
     * 汇总统计缓存：缓存过期后的并发请求只触发一次全量扫描，其余请求等同一份结果。
     * <p>
     * 之前是 volatile + 时间戳 + synchronized 全锁，缓存过期那一刻所有请求都堵在锁上排队，
     * 等第一个扫完 90 天日志才一起拿到结果；换成本类后大家共享同一次加载。
     */
    private final CacheWithOnceLoadHelper<String, Map<String, Object>> summaryHelper;

    public AccessLogStore(Path activePath) {
        this(activePath, new Path[0]);
    }

    /**
     * @param legacyPaths 历史日志文件（旧版本写在别处的活动文件）。构造时若目标目录里还没有
     *                    同一天的归档，会把旧文件的最后记录日期作为归档名复制进来，
     *                    这样历史访问数据不会因为换目录而丢失；旧文件本身不动。
     */
    public AccessLogStore(Path activePath, Path... legacyPaths) {
        // 必须建在下面的 importLegacy / rotateActive 之前：它们会调用 invalidate 让汇总失效
        this.summaryHelper = CacheWithOnceLoadHelper.<String, Map<String, Object>>builder(k -> buildSummary())
                .cacheExpireMs(SUMMARY_CACHE_MS)
                .cacheMaxSize(1)
                // 扫日志失败多半是文件被占用/坏了，重试意义不大，直接进冷却
                .maxRetry(0)
                .loadTimeoutMs(SUMMARY_LOAD_TIMEOUT_MS)
                // 全量汇总只有一份，单线程加载足够；队列留 2 备用
                .pool(1, 1, 2)
                .holderMapMaxSize(4)
                .failCoolDownMs(SUMMARY_FAIL_COOL_DOWN_MS)
                .build();
        this.activePath = activePath;
        Path parent = activePath.getParent();
        this.dir = parent == null ? Paths.get(".") : parent;

        // 活动文件名去掉扩展名作为归档前缀：client-info.log → client-info，access.log → access
        String fileName = activePath.getFileName() == null ? "access-log" : activePath.getFileName().toString();
        int dot = fileName.lastIndexOf('.');
        this.activeName = fileName;
        this.baseName = dot > 0 ? fileName.substring(0, dot) : fileName;
        this.archiveGlob = baseName + "*.log";

        try {
            Files.createDirectories(dir);
        } catch (IOException ignored) {
        }
        synchronized (lock) {
            ensureWriter();
            importLegacy(legacyPaths);
            cleanupLocked();
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            synchronized (lock) {
                closeWriterLocked();
            }
            summaryHelper.shutdown();
        }, "access-log-shutdown"));
    }

    /**
     * 追加一条 JSONL。只写入内存缓冲，读取尾部/汇总前会同步 flush。
     */
    public void append(String line) {
        if (line == null || line.trim().isEmpty()) {
            return;
        }
        synchronized (lock) {
            ensureWriter();
            try {
                writer.write(line);
                writer.newLine();
            } catch (IOException e) {
                throw new UncheckedIOException("写入访问日志失败: " + activePath, e);
            }
            appendCount++;
            // 这里刻意不 invalidate：埋点每来一个访客就写一条，若每次写都让缓存失效，
            // 正在进行的全量扫描会被 holder.reset() 打断并取消，报表反而拿到空结果。
            // 汇总本身按 5 秒 TTL 刷新，访问统计晚几秒无感。
        }
    }

    /**
     * 立即把异步缓冲刷到磁盘，保证随后读取的尾部/汇总包含最新记录。
     */
    public void flush() {
        synchronized (lock) {
            flushLocked();
        }
    }

    private void flushLocked() {
        if (writer != null) {
            try {
                writer.flush();
            } catch (IOException ignored) {
                // 磁盘异常时保留已写入内容，读取端按实际文件返回
            }
        }
    }

    private void closeWriterLocked() {
        if (writer != null) {
            try {
                writer.close();
            } catch (IOException ignored) {
            }
            writer = null;
        }
    }

    /**
     * 读取末尾 N 行；maxLines <= 0 表示全量（仅保留给显式导出/排障使用）。
     * 会优先从最新的活动文件倒读，不够再往前读归档文件。
     */
    public Tail tail(int maxLines) throws IOException {
        synchronized (lock) {
            flushLocked();
            List<Path> files = listFilesNewestFirst();
            if (files.isEmpty()) {
                return null;
            }
            List<String> result = new ArrayList<>();
            int remaining = maxLines > 0 ? maxLines : Integer.MAX_VALUE;
            for (Path file : files) {
                List<String> block = readTail(file, remaining);
                if (!block.isEmpty()) {
                    result.addAll(0, block);
                }
                if (maxLines > 0) {
                    remaining = maxLines - result.size();
                    if (remaining <= 0) {
                        break;
                    }
                }
            }
            if (maxLines > 0 && result.size() > maxLines) {
                result = new ArrayList<>(result.subList(result.size() - maxLines, result.size()));
            }
            return new Tail(result, result.size(), lastModified(files.get(0)), files.get(0));
        }
    }

    /**
     * 全量汇总：KPI、按天访问/UV、24 小时分布、浏览器/系统/设备/地区/IP Top。
     * <p>
     * 统计基于所有未过期的 JSONL 文件，按 5 秒缓存复用。缓存过期后的并发请求由
     * {@link CacheWithOnceLoadHelper} 合并成一次扫描，不会各自排队重扫一遍；
     * 扫描失败后的 5 秒内直接返回空结果，避免坏文件把 CPU 反复占满。
     */
    public Map<String, Object> summary() {
        try {
            return summaryHelper.get(SUMMARY_KEY, SUMMARY_WAIT_TIMEOUT_MS);
        } catch (Exception e) {
            log.warn("访问日志汇总失败，本次返回空结果：{}", e.getMessage());
            return Collections.emptyMap();
        }
    }

    /**
     * 汇总的实际加载：只在取文件快照时持锁，扫描全程不占锁。
     * <p>
     * 扫描才是大头（日志攒满时要把几十上百个文件逐行解析），如果还压在 synchronized 里，
     * 这段时间所有 append 都会被堵住，埋点写入跟着一起卡。
     */
    private Map<String, Object> buildSummary() {
        List<Path> files;
        synchronized (lock) {
            // 只在这一小段持锁：把缓冲刷盘，并拿到当前的文件快照
            flushLocked();
            files = listFilesOldestFirst();
        }
        SummaryBuilder builder = new SummaryBuilder();
        long modified = 0;
        for (Path file : files) {
            modified = Math.max(modified, lastModified(file));
            try (Stream<String> lines = Files.lines(file, StandardCharsets.UTF_8)) {
                lines.forEach(builder);
            } catch (IOException ignored) {
                // 单个归档损坏、或刚好被 rotate 改名，跳过继续，不拖垮整个可视化
            }
        }
        Map<String, Object> data = builder.build(files, modified);
        data.put("file", getLogFileLabel());
        return data;
    }

    public boolean hasAnyFile() {
        synchronized (lock) {
            return !listFilesOldestFirst().isEmpty();
        }
    }

    /**
     * 活动文件路径（相对工作目录的原始路径），供 HTTP 层展示/写响应头。
     */
    public Path getActivePath() {
        return activePath;
    }

    /**
     * 活动文件路径的可读形式，统一用 {@code /} 分隔，便于前端展示：
     * {@code logs/access_log/client-info.log}。
     */
    public String getLogFileLabel() {
        return activePath.toString().replace('\\', '/');
    }

    /**
     * 一次性导入旧位置的日志文件：只复制、不移动、不删除原文件。
     * <p>
     * 归档名取旧文件最后一条记录的日期；若目标目录里已存在当天归档则跳过，
     * 避免重复启动时把同一批数据统计两遍。
     */
    private void importLegacy(Path... legacyPaths) {
        if (legacyPaths == null || legacyPaths.length == 0) {
            return;
        }
        Path targetDir = dir.toAbsolutePath().normalize();
        for (Path legacy : legacyPaths) {
            if (legacy == null) {
                continue;
            }
            try {
                if (!Files.isRegularFile(legacy) || safeSize(legacy) == 0) {
                    continue;
                }
                Path abs = legacy.toAbsolutePath().normalize();
                if (abs.equals(activePath.toAbsolutePath().normalize())) {
                    continue;
                }
                Path absParent = abs.getParent();
                if (absParent != null && absParent.equals(targetDir)) {
                    continue;
                }
                LocalDate day = lastRecordDate(legacy);
                if (day == null) {
                    day = lastModifiedDay(legacy);
                }
                if (day == null) {
                    continue;
                }
                Path target = dir.resolve(archiveName(day.format(DAY_FMT)));
                if (Files.exists(target)) {
                    continue;
                }
                Files.copy(legacy, target, StandardCopyOption.COPY_ATTRIBUTES);
                summaryHelper.invalidate(SUMMARY_KEY);
            } catch (Exception ignored) {
                // 导入失败不影响新日志正常写入
            }
        }
    }

    /**
     * 取文件最后一条记录的时间（JSON 的 t 字段），用于给导入的历史文件命名。
     */
    private LocalDate lastRecordDate(Path file) {
        try {
            List<String> last = readTail(file, 1);
            if (last.isEmpty()) {
                return null;
            }
            String line = last.get(last.size() - 1).trim();
            if (!line.startsWith("{")) {
                return null;
            }
            String t = JSONUtil.parseObj(line).getStr("t");
            if (StrUtil.isBlank(t) || t.length() < 10) {
                return null;
            }
            return LocalDate.parse(t.substring(0, 10), DAY_FMT);
        } catch (Exception e) {
            return null;
        }
    }

    private void ensureWriter() {
        LocalDate today = LocalDate.now();
        boolean rotate = false;
        LocalDate rotateName = today;

        if (writer == null) {
            if (Files.exists(activePath)) {
                LocalDate modifiedDay = lastModifiedDay(activePath);
                rotate = (modifiedDay != null && !modifiedDay.equals(today))
                        || safeSize(activePath) >= MAX_ACTIVE_BYTES;
                if (rotate && modifiedDay != null && !modifiedDay.equals(today)) {
                    rotateName = modifiedDay;
                }
            }
        } else {
            rotate = !today.equals(writerDay);
            if (rotate && writerDay != null) {
                rotateName = writerDay;
            }
            if (!rotate && appendCount > 0 && appendCount % 100 == 0) {
                rotate = safeSize(activePath) >= MAX_ACTIVE_BYTES;
            }
        }

        if (rotate) {
            closeWriterLocked();
            rotateActive(rotateName);
        }

        if (writer == null) {
            try {
                writer = Files.newBufferedWriter(activePath, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException e) {
                throw new UncheckedIOException("打开访问日志失败: " + activePath, e);
            }
            writerDay = today;
            appendCount = 0;
        }
    }

    private void rotateActive(LocalDate dateForName) {
        if (!Files.exists(activePath) || safeSize(activePath) == 0) {
            return;
        }
        String date = dateForName.format(DAY_FMT);
        Path target = dir.resolve(archiveName(date));
        int seq = 1;
        while (Files.exists(target)) {
            target = dir.resolve(archiveName(date + "-" + seq));
            seq++;
        }
        try {
            Files.createDirectories(dir);
            try {
                Files.move(activePath, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFailed) {
                Files.move(activePath, target);
            }
            summaryHelper.invalidate(SUMMARY_KEY);
            cleanupLocked();
        } catch (IOException ignored) {
            // 切分失败时继续写活动文件，至少不丢日志
        }
    }

    private void cleanupLocked() {
        LocalDate cutoff = LocalDate.now().minusDays(MAX_HISTORY_DAYS);
        for (Path file : listArchives()) {
            LocalDate day = archiveDate(file);
            if (day != null && day.isBefore(cutoff)) {
                try {
                    Files.deleteIfExists(file);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private List<Path> listFilesNewestFirst() {
        List<Path> files = listArchives();
        if (Files.exists(activePath) && safeSize(activePath) > 0) {
            files.add(activePath);
        }
        files.sort(Comparator
                .comparingLong((Path p) -> p.equals(activePath) ? Long.MAX_VALUE : lastModified(p))
                .reversed()
                .thenComparing(p -> p.getFileName().toString(), Comparator.reverseOrder()));
        return files;
    }

    private List<Path> listFilesOldestFirst() {
        List<Path> files = listArchives();
        if (Files.exists(activePath) && safeSize(activePath) > 0) {
            files.add(activePath);
        }
        files.sort(Comparator
                .comparingLong(this::lastModified)
                .thenComparing(p -> p.getFileName().toString()));
        return files;
    }

    private List<Path> listArchives() {
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, archiveGlob)) {
            for (Path file : stream) {
                if (archiveDate(file) != null) {
                    files.add(file);
                }
            }
        } catch (IOException ignored) {
        }
        return files;
    }

    /**
     * 判断是否为归档文件，并取出文件名里的日期。
     * <p>
     * 不写死前缀：活动文件名去掉扩展名就是前缀（client-info / access …）；
     * 前缀后只接受「分割符 + 日期 + 可选序号」，例如：
     * client-info.2026-12-04.log、client-info-2026-12-04-1.log；
     * client-info-bak.2026-12-04.log 这类备份件不会被当成归档计入统计。
     */
    private LocalDate archiveDate(Path file) {
        Path namePath = file.getFileName();
        if (namePath == null) {
            return null;
        }
        String name = namePath.toString();
        if (name.equals(activeName) || !name.endsWith(".log") || !name.startsWith(baseName)) {
            return null;
        }
        String rest = name.substring(baseName.length(), name.length() - 4);
        Matcher m = ARCHIVE_SUFFIX.matcher(rest);
        if (!m.matches()) {
            return null;
        }
        try {
            return LocalDate.parse(m.group(1), DAY_FMT);
        } catch (Exception e) {
            return null;
        }
    }

    private String archiveName(String datePart) {
        return baseName + "." + datePart + ".log";
    }

    private List<String> readTail(Path file, int maxLines) throws IOException {
        if (!Files.exists(file)) {
            return Collections.emptyList();
        }
        if (maxLines <= 0) {
            return Files.readAllLines(file, StandardCharsets.UTF_8);
        }
        long length = Files.size(file);
        if (length <= 0) {
            return Collections.emptyList();
        }

        List<byte[]> chunks = new ArrayList<>();
        long pos = length;
        int newlineCount = 0;
        int chunkSize = 8192;
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
            while (pos > 0 && newlineCount <= maxLines) {
                int step = (int) Math.min(chunkSize, pos);
                pos -= step;
                byte[] chunk = new byte[step];
                raf.seek(pos);
                raf.readFully(chunk);
                for (byte b : chunk) {
                    if (b == '\n') {
                        newlineCount++;
                    }
                }
                chunks.add(chunk);
            }
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = chunks.size() - 1; i >= 0; i--) {
            out.write(chunks.get(i));
        }
        String text = new String(out.toByteArray(), StandardCharsets.UTF_8);
        String[] parts = text.split("\n", -1);
        int start = pos > 0 ? 1 : 0; // 从文件中间开始读时，第一段可能是半行
        int end = parts.length;
        if (end > start && parts[end - 1].isEmpty()) {
            end--;
        }

        List<String> lines = new ArrayList<>();
        for (int i = start; i < end; i++) {
            String line = parts[i].replace("\r", "").trim();
            if (!line.isEmpty()) {
                lines.add(line);
            }
        }
        if (lines.size() > maxLines) {
            return new ArrayList<>(lines.subList(lines.size() - maxLines, lines.size()));
        }
        return lines;
    }

    private LocalDate lastModifiedDay(Path file) {
        try {
            return LocalDateTime.ofInstant(
                    Files.getLastModifiedTime(file).toInstant(), ZoneId.systemDefault()).toLocalDate();
        } catch (IOException e) {
            return null;
        }
    }

    private long lastModified(Path file) {
        try {
            return Files.getLastModifiedTime(file).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    private long safeSize(Path file) {
        try {
            return Files.size(file);
        } catch (IOException e) {
            return 0L;
        }
    }

    /**
     * 读取结果，供 HTTP 层直接设置响应头/正文。
     */
    public static class Tail {
        private final List<String> lines;
        private final int loaded;
        private final long modified;
        private final Path file;

        public Tail(List<String> lines, int loaded, long modified, Path file) {
            this.lines = lines;
            this.loaded = loaded;
            this.modified = modified;
            this.file = file;
        }

        public List<String> getLines() {
            return lines;
        }

        public int getLoaded() {
            return loaded;
        }

        public long getModified() {
            return modified;
        }

        public Path getFile() {
            return file;
        }
    }

    private static class DayAgg {
        private long visits;
        private final Set<String> visitors = new HashSet<>();
    }

    private static class SummaryBuilder implements Consumer<String> {
        private long lines;
        private long records;
        private final Set<String> visitors = new HashSet<>();
        private final Set<String> ips = new HashSet<>();
        private final Set<String> cities = new HashSet<>();
        private final Set<String> days = new HashSet<>();
        private final Map<String, DayAgg> daily = new HashMap<>();
        private final int[] hours = new int[24];
        private final int[] last24 = new int[24];
        private final Map<String, Integer> browsers = new HashMap<>();
        private final Map<String, Integer> systems = new HashMap<>();
        private final Map<String, Integer> devices = new HashMap<>();
        private final Map<String, Integer> regions = new HashMap<>();
        private final Map<String, Integer> ipTop = new HashMap<>();
        private String last;
        private final LocalDateTime now = LocalDateTime.now();

        @Override
        public void accept(String raw) {
            lines++;
            if (StrUtil.isBlank(raw) || !raw.trim().startsWith("{")) {
                return;
            }
            JSONObject o;
            try {
                o = JSONUtil.parseObj(raw);
            } catch (Exception e) {
                return;
            }
            String t = o.getStr("t");
            if (StrUtil.isBlank(t) || t.length() < 19) {
                return;
            }
            LocalDateTime time;
            try {
                time = LocalDateTime.parse(t, TIME_FMT);
            } catch (Exception e) {
                return;
            }
            records++;
            String day = t.substring(0, 10);
            int hour = time.getHour();
            String ip = clean(o.getStr("ip"));
            String cid = clean(o.getStr("cid"));
            String visitor = StrUtil.isBlank(cid) ? ip : cid;

            if (!visitor.isEmpty()) {
                visitors.add(visitor);
            }
            if (!ip.isEmpty()) {
                ips.add(ip);
                inc(ipTop, ip);
            }
            String geo = clean(o.getStr("geo"));
            String city = cityOf(geo);
            if (!city.isEmpty()) {
                cities.add(city);
                inc(regions, city);
            }
            days.add(day);
            DayAgg agg = daily.get(day);
            if (agg == null) {
                agg = new DayAgg();
                daily.put(day, agg);
            }
            agg.visits++;
            if (!visitor.isEmpty()) {
                agg.visitors.add(visitor);
            }
            if (hour >= 0 && hour < 24) {
                hours[hour]++;
            }
            if (last == null || t.compareTo(last) > 0) {
                last = t;
            }

            long ago = ChronoUnit.HOURS.between(time, now);
            if (ago >= 0 && ago < 24) {
                last24[23 - (int) ago]++;
            }

            inc(browsers, clean(o.getStr("browser")));
            inc(systems, clean(o.getStr("os")));
            String device = clean(o.getStr("device"));
            String app = clean(o.getStr("app"));
            inc(devices, app.isEmpty() ? device : device + " / " + app);
        }

        private Map<String, Object> build(List<Path> files, long modified) {
            List<String> dayList = new ArrayList<>(days);
            Collections.sort(dayList);
            List<Map<String, Object>> dailyList = new ArrayList<>();
            for (String day : dayList) {
                DayAgg agg = daily.get(day);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("day", day);
                item.put("visits", agg == null ? 0 : agg.visits);
                item.put("uv", agg == null ? 0 : agg.visitors.size());
                dailyList.add(item);
            }

            List<String> devicesList = new ArrayList<>(devices.keySet());
            Collections.sort(devicesList);
            List<String> browsersList = new ArrayList<>(browsers.keySet());
            Collections.sort(browsersList);
            List<String> dayDesc = new ArrayList<>(dayList);
            Collections.reverse(dayDesc);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("total", records);
            out.put("totalLines", lines);
            out.put("uniqueVisitors", visitors.size());
            out.put("uniqueIps", ips.size());
            out.put("cities", cities.size());
            out.put("days", dayList.size());
            out.put("avgPerDay", dayList.isEmpty() ? 0 : Math.round((double) records / dayList.size()));
            out.put("last", last == null ? "" : last);
            out.put("range", dayList.isEmpty() ? "" : dayList.get(0) + " ~ " + dayList.get(dayList.size() - 1));
            out.put("daily", dailyList);
            out.put("hours", hours);
            out.put("hourLast24", last24);
            out.put("browser", browsers);
            out.put("os", systems);
            out.put("device", devices);
            out.put("region", regions);
            out.put("ipTop", ipTop);
            out.put("devices", devicesList);
            out.put("browsers", browsersList);
            out.put("daysList", dayDesc);
            List<String> fileNames = new ArrayList<>();
            for (Path file : files) {
                fileNames.add(file.getFileName().toString());
            }
            out.put("files", fileNames);
            out.put("modified", modified);
            return out;
        }

        private static String cityOf(String geo) {
            if (StrUtil.isBlank(geo)) {
                return "";
            }
            String[] parts = geo.trim().split("\\s+");
            if (parts.length >= 3) {
                return parts[2];
            }
            if (parts.length >= 2) {
                return parts[1];
            }
            return parts[0];
        }

        private static String clean(String s) {
            return s == null ? "" : s.trim();
        }

        private static void inc(Map<String, Integer> map, String key) {
            if (StrUtil.isBlank(key)) {
                return;
            }
            map.put(key, map.getOrDefault(key, 0) + 1);
        }
    }
}
