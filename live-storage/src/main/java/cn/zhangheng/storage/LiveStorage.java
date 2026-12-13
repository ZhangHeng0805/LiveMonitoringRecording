package cn.zhangheng.storage;

import cn.zhangheng.storage.bean.AlertRecord;
import cn.zhangheng.storage.bean.LiveSession;
import cn.zhangheng.storage.bean.MetricPoint;
import cn.zhangheng.storage.bean.RecordFileInfo;
import cn.zhangheng.storage.dao.AlertDao;
import cn.zhangheng.storage.dao.MetricDao;
import cn.zhangheng.storage.dao.RecordFileDao;
import cn.zhangheng.storage.dao.SessionDao;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.sql.SQLException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: 场次与指标存储门面。对外只暴露“开会话 / 采样 / 关会话 / 记录制文件 / 查询”五类能力，
 * 内部 SQL 细节全部收敛在 DAO 里，业务模块不需要关心 SQLite。
 */
public class LiveStorage {

    private static final Logger log = LoggerFactory.getLogger(LiveStorage.class);

    private static volatile LiveStorage INSTANCE;

    /** 孤儿录制文件找场次时的宽限期：转码可能比场次结束晚很多 */
    private static final long ORPHAN_GRACE_MS = 6L * 60 * 60 * 1000;

    private final StorageConfig config;
    private final SqliteDb db;
    private final SessionDao sessionDao;
    private final MetricDao metricDao;
    private final RecordFileDao recordFileDao;
    private final AlertDao alertDao;
    private ScheduledExecutorService purgeScheduler;

    private LiveStorage(StorageConfig config, SqliteDb db) {
        this.config = config;
        this.db = db;
        this.sessionDao = new SessionDao(db);
        this.metricDao = new MetricDao(db);
        this.recordFileDao = new RecordFileDao(db);
        this.alertDao = new AlertDao(db);
    }

    /**
     * 启动存储：可重复调用，只有第一次真正建库
     */
    public static synchronized LiveStorage start(StorageConfig config) throws SQLException {
        if (INSTANCE != null) {
            return INSTANCE;
        }
        StorageConfig cfg = config == null ? StorageConfig.defaults() : config;
        if (!cfg.isEnabled()) {
            log.info("场次存储已关闭（storage.enabled=false），跳过初始化");
            return null;
        }
        File file = cfg.resolveDbFile();
        SqliteDb db = new SqliteDb(file, cfg.getBusyTimeoutMs());
        db.init();
        LiveStorage storage = new LiveStorage(cfg, db);
        storage.recoverDanglingSessions();
        storage.repairOrphanRecordFiles();
        storage.normalizeAlertCategories();
        storage.purgeExpired();
        storage.startPurgeTask();
        INSTANCE = storage;
        log.info("场次存储启动完成：{}（采样间隔 {}s，保留 {} 天）",
                file.getAbsolutePath(), cfg.getSampleIntervalSec(), cfg.getRetentionDays());
        return storage;
    }

    /**
     * 已启动的实例；未启动或已关闭返回 null（调用方按“不记录”处理）
     */
    public static LiveStorage getInstance() {
        return INSTANCE;
    }

    public static synchronized void shutdown() {
        LiveStorage storage = INSTANCE;
        INSTANCE = null;
        if (storage != null) {
            storage.close();
        }
    }

    private void close() {
        if (purgeScheduler != null) {
            purgeScheduler.shutdownNow();
            purgeScheduler = null;
        }
        db.close();
        log.info("场次存储已关闭");
    }

    public StorageConfig getConfig() {
        return config;
    }

    public File getDbFile() {
        return db.getFile();
    }

    /** 采样最小间隔（毫秒），供埋点层节流 */
    public long getSampleIntervalMs() {
        return Math.max(1, config.getSampleIntervalSec()) * 1000L;
    }

    public static boolean isReady() {
        return INSTANCE != null;
    }

    // ------------------------------------------------------------------ 写入

    /**
     * 开启新场次。同一房间若残留未结束场次（异常退出、漏掉下播回调），先补结束再开新的，
     * 保证“一个房间同一时刻最多一条进行中记录”。
     */
    public long openSession(String roomId, String platform, String roomName, String title,
                            Integer online, Long totalView, Long likeCount) throws SQLException {
        closeOpenSessions(roomId, "自动收尾");
        LiveSession s = new LiveSession();
        s.setRoomId(roomId);
        s.setPlatform(platform);
        s.setRoomName(roomName);
        s.setTitle(title);
        s.setStartedAt(System.currentTimeMillis());
        s.setLastOnline(online);
        s.setPeakOnline(online);
        s.setTotalView(totalView);
        s.setLikeCount(likeCount);
        long id = sessionDao.insert(s);
        log.info("场次开始记录：id={} {} [{}] {}", id, platform, roomId, roomName);
        return id;
    }

    /**
     * 写一条采样点并同步刷新场次聚合
     */
    public void sample(long sessionId, String roomId, Integer online, Long totalView, Long likeCount)
            throws SQLException {
        if (sessionId <= 0) {
            return;
        }
        MetricPoint p = new MetricPoint();
        p.setSessionId(sessionId);
        p.setRoomId(roomId);
        p.setTs(System.currentTimeMillis());
        p.setOnline(online);
        p.setTotalView(totalView);
        p.setLikeCount(likeCount);
        metricDao.insert(p);
        sessionDao.updateProgress(sessionId, online, totalView, likeCount);
    }

    /**
     * 结束场次（幂等：已结束的不再改动）
     */
    public void closeSession(long sessionId, Integer lastOnline, String reason) throws SQLException {
        if (sessionId <= 0) {
            return;
        }
        sessionDao.close(sessionId, System.currentTimeMillis(), lastOnline, reason);
        log.info("场次结束记录：id={} 原因={}", sessionId, reason);
    }

    /**
     * 记录一个录制产物；同时累加场次的文件数与体积
     */
    public void addRecordFile(long sessionId, String roomId, String filePath,
                              long sizeBytes, long durationMs, String definition) throws SQLException {
        if (filePath == null || filePath.isEmpty()) {
            return;
        }
        File f = new File(filePath);
        RecordFileInfo info = new RecordFileInfo();
        info.setSessionId(sessionId > 0 ? sessionId : null);
        info.setRoomId(roomId);
        info.setFilePath(f.getAbsolutePath());
        info.setFileName(f.getName());
        info.setSizeBytes(sizeBytes > 0 ? sizeBytes : (f.exists() ? f.length() : 0L));
        info.setDurationMs(durationMs > 0 ? durationMs : null);
        info.setDefinition(definition);
        info.setCreatedAt(System.currentTimeMillis());
        boolean firstTime = !recordFileDao.exists(info.getFilePath());
        recordFileDao.upsert(info);
        // 只有首次登记才累加场次统计，转码后同路径二次上报不重复计数
        if (sessionId > 0 && firstTime) {
            sessionDao.addRecordStat(sessionId, info.getSizeBytes() == null ? 0 : info.getSizeBytes());
        }
    }

    /**
     * 转码成功：把「原文件 flv」那条换成「成品 mp4」那条，同一段录像在历史里只留一条。
     * 原文件登记时已经累加过场次统计，这里不再重复累加。
     */
    public void replaceRecordFile(long sessionId, String roomId, String oldPath, String newPath,
                                  long sizeBytes, long durationMs, String definition) throws SQLException {
        if (newPath == null || newPath.isEmpty()) {
            return;
        }
        File f = new File(newPath);
        // 先判断「原文件那条」在不在：在就说明已经计过数，替换后不能再累加一次
        boolean hadOld = oldPath != null && !oldPath.isEmpty()
                && recordFileDao.exists(new File(oldPath).getAbsolutePath());
        if (hadOld && !new File(oldPath).getAbsolutePath().equalsIgnoreCase(f.getAbsolutePath())) {
            recordFileDao.deleteByPath(new File(oldPath).getAbsolutePath());
        }
        RecordFileInfo info = new RecordFileInfo();
        info.setSessionId(sessionId > 0 ? sessionId : null);
        info.setRoomId(roomId);
        info.setFilePath(f.getAbsolutePath());
        info.setFileName(f.getName());
        info.setSizeBytes(sizeBytes > 0 ? sizeBytes : (f.exists() ? f.length() : 0L));
        info.setDurationMs(durationMs > 0 ? durationMs : null);
        info.setDefinition(definition);
        info.setCreatedAt(System.currentTimeMillis());
        boolean firstTime = !hadOld && !recordFileDao.exists(info.getFilePath());
        recordFileDao.upsert(info);
        if (sessionId > 0 && firstTime) {
            sessionDao.addRecordStat(sessionId, info.getSizeBytes() == null ? 0 : info.getSizeBytes());
        }
    }

    /** 该房间最近一场的 id；没有历史返回 0 */
    public long latestSessionId(String roomId) throws SQLException {
        return sessionDao.findLatestIdByRoom(roomId);
    }

    /**
     * 收尾某房间所有进行中场次（监听停止时调用）
     */
    public void closeOpenSessions(String roomId, String reason) throws SQLException {
        List<Long> ids = sessionDao.findOpenSessions(roomId);
        for (Long id : ids) {
            Long lastTs = sessionDao.findLastSampleTs(id);
            // 用最后一次采样时间收尾，避免把进程停掉之后的时间也算进时长
            if (lastTs != null && lastTs > 0) {
                sessionDao.close(id, lastTs, null, reason);
            } else {
                sessionDao.close(id, System.currentTimeMillis(), null, reason);
            }
        }
    }

    // ------------------------------------------------------------------ 查询

    public List<LiveSession> listSessions(String roomId, String platform, String keyword,
                                          long from, long to, int limit, int offset)
            throws SQLException {
        return sessionDao.list(roomId, platform, keyword, from, to, limit, offset);
    }

    public int countSessions(String roomId, String platform, String keyword, long from, long to) throws SQLException {
        return sessionDao.count(roomId, platform, keyword, from, to);
    }

    public LiveSession findSession(long id) throws SQLException {
        return sessionDao.findById(id);
    }

    public List<MetricPoint> listMetrics(long sessionId, int limit) throws SQLException {
        return sessionDao.findById(sessionId) == null
                ? Collections.<MetricPoint>emptyList()
                : metricDao.listBySession(sessionId, limit);
    }

    public List<RecordFileInfo> listRecordFiles(long sessionId) throws SQLException {
        return recordFileDao.listBySession(sessionId);
    }

    public Map<String, Object> overview(String roomId, String platform, String keyword, long from, long to)
            throws SQLException {
        return sessionDao.overview(roomId, platform, keyword, from, to);
    }

    public List<Map<String, Object>> listRooms(int limit) throws SQLException {
        return sessionDao.listRooms(limit);
    }

    // ------------------------------------------------------------------ 告警

    /**
     * 记录一条告警（含各渠道发送结果），便于历史页追溯「什么时候、因为什么、推没推出去」
     */
    public long recordAlert(AlertRecord record) throws SQLException {
        if (record == null) {
            return 0;
        }
        if (record.getTs() <= 0) {
            record.setTs(System.currentTimeMillis());
        }
        return alertDao.insert(record);
    }

    public List<AlertRecord> listAlerts(long from, long to, String level, String category, String keyword,
                                        int limit, int offset) throws SQLException {
        return alertDao.list(from, to, level, category, keyword, limit, offset);
    }

    public int countAlerts(long from, long to, String level, String category, String keyword) throws SQLException {
        return alertDao.count(from, to, level, category, keyword);
    }

    public Map<String, Integer> countAlertsByLevel(long from, long to, String category, String keyword) throws SQLException {
        return alertDao.countByLevel(from, to, category, keyword);
    }

    public List<String> listAlertCategories(long from, long to) throws SQLException {
        return alertDao.categories(from, to);
    }

    // ------------------------------------------------------------------ 维护

    /**
     * 启动时把上次异常退出留下的“进行中场次”补上结束时间
     */
    private void recoverDanglingSessions() {
        try {
            List<Long> ids = sessionDao.findAllOpenSessions();
            if (ids.isEmpty()) {
                return;
            }
            for (Long id : ids) {
                Long lastTs = sessionDao.findLastSampleTs(id);
                long end = lastTs != null && lastTs > 0 ? lastTs : System.currentTimeMillis();
                sessionDao.close(id, end, null, "进程未正常退出");
            }
            log.info("已补收尾 {} 条上次未正常结束的场次", ids.size());
        } catch (SQLException e) {
            log.warn("补齐历史场次结束时间失败：{}", e.getMessage());
        }
    }

    /**
     * 把没有归属场次的录制文件挂回对应场次。
     * <p>
     * 旧逻辑在转码结束时才从内存里取「当前场次 id」，而大文件转码常常在下播收尾之后才完成，
     * 取到的就是 0，这条录像在历史详情里永远查不到。这里按房间 + 登记时间做一次补偿，
     * 让已经产生的孤儿记录（以及任何漏归属的记录）重新出现。
     */
    private void repairOrphanRecordFiles() {
        try {
            List<RecordFileInfo> orphans = recordFileDao.listOrphans();
            if (orphans.isEmpty()) {
                return;
            }
            int fixed = 0;
            for (RecordFileInfo f : orphans) {
                long ts = f.getCreatedAt();
                // 宽限 6 小时：转码再慢，也不会比「场次结束 + 6h」更晚
                long sessionId = sessionDao.findSessionIdAt(f.getRoomId(), ts, ORPHAN_GRACE_MS);
                if (sessionId <= 0) {
                    continue;
                }
                recordFileDao.attachSession(f.getId(), sessionId);
                sessionDao.addRecordStat(sessionId, f.getSizeBytes() == null ? 0 : f.getSizeBytes());
                fixed++;
            }
            if (fixed > 0) {
                log.info("已把 {} 条未归属场次的录制文件挂回对应场次", fixed);
            }
        } catch (SQLException e) {
            log.warn("补偿录制文件归属失败：{}", e.getMessage());
        }
    }

    /**
     * 历史告警分类归一，保证旧记录也能被新分类筛选到
     */
    private void normalizeAlertCategories() {
        try {
            int changed = alertDao.normalizeLegacyCategories();
            if (changed > 0) {
                log.info("已归一 {} 条历史告警分类", changed);
            }
        } catch (SQLException e) {
            log.warn("归一历史告警分类失败：{}", e.getMessage());
        }
    }

    /**
     * 清理超过保留期的采样点；场次与录制文件长期保留（数据量小且是资产记录）
     */
    public int purgeExpired() {
        int days = config.getRetentionDays();
        if (days <= 0) {
            return 0;
        }
        long cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(days);
        try {
            int deleted = metricDao.deleteBefore(cutoff);
            int alerts = alertDao.deleteBefore(cutoff);
            if (deleted > 0 || alerts > 0) {
                log.info("清理过期数据：采样点 {} 条、告警 {} 条（保留 {} 天）", deleted, alerts, days);
            }
            return deleted;
        } catch (SQLException e) {
            log.warn("清理过期数据失败：{}", e.getMessage());
            return 0;
        }
    }

    private void startPurgeTask() {
        purgeScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "live-storage-purge");
            t.setDaemon(true);
            return t;
        });
        purgeScheduler.scheduleWithFixedDelay(this::purgeExpired, 6, 24, TimeUnit.HOURS);
    }
}
