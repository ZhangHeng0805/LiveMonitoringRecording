package cn.zhangheng.record.service;

import cn.zhangheng.common.setting.ConfigKit;
import cn.zhangheng.record.bean.Room;
import cn.zhangheng.record.bean.Setting;
import cn.zhangheng.storage.LiveStorage;
import cn.zhangheng.storage.StorageConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: 监听过程埋点桥：把「开播 / 每个监听周期 / 下播 / 录制完成」四个时机翻译成存储写入。
 * <p>
 * 这层只做三件事：懒启动存储、维护「房间 → 当前场次 id」映射、按采样间隔节流。
 * 所有异常都吞掉并降级为一条 warn：统计数据不能影响直播监听与录制本身。
 */
public final class SessionRecorder {

    private static final Logger log = LoggerFactory.getLogger(SessionRecorder.class);

    /** 房间键 → 当前场次 id */
    private static final Map<String, Long> SESSION_IDS = new ConcurrentHashMap<>();
    /** 房间键 → 上次采样时间，用于按 storage.sampleIntervalSec 节流 */
    private static final Map<String, Long> LAST_SAMPLE_MS = new ConcurrentHashMap<>();

    private static volatile LiveStorage storage;
    private static volatile boolean started = false;

    private SessionRecorder() {
    }

    /**
     * 懒启动：第一次真正需要写数据时才建库，避免只做解析/播放时也创建数据库文件
     *
     * @return 可用实例，未开启或启动失败返回 null
     */
    public static LiveStorage storage() {
        if (started) {
            return storage;
        }
        synchronized (SessionRecorder.class) {
            if (started) {
                return storage;
            }
            try {
                Setting setting = ConfigKit.get(Setting.class);
                StorageConfig config = new StorageConfig();
                config.setEnabled(setting.isStorageEnabled());
                config.setDbPath(setting.getStoragePath());
                config.setSampleIntervalSec(setting.getStorageSampleIntervalSec());
                config.setRetentionDays(setting.getStorageRetentionDays());
                storage = LiveStorage.start(config);
                if (storage != null) {
                    // 进程正常/被系统结束前把连接关掉，避免 WAL 文件残留
                    Runtime.getRuntime().addShutdownHook(new Thread(SessionRecorder::shutdown, "live-storage-shutdown"));
                }
            } catch (Exception e) {
                log.warn("场次存储启动失败，本次运行不上报统计数据：{}", e.getMessage());
                storage = null;
            } finally {
                started = true;
            }
        }
        return storage;
    }

    /**
     * 开播：建立场次。重复调用（监听循环重启、开播回调再次触发）不会新建场次
     */
    public static void open(Room room) {
        LiveStorage store = storage();
        if (store == null || room == null) {
            return;
        }
        String key = key(room);
        if (SESSION_IDS.containsKey(key)) {
            return;
        }
        try {
            Map<String, Long> stat = safeSnapshot(room);
            long id = store.openSession(room.getId(), platformOf(room), room.getNickname(), room.getTitle(),
                    intOf(stat.get(Room.STAT_ONLINE)),
                    stat.get(Room.STAT_TOTAL),
                    stat.get(Room.STAT_LIKE));
            SESSION_IDS.put(key, id);
            LAST_SAMPLE_MS.put(key, System.currentTimeMillis());
        } catch (Exception e) {
            log.warn("场次开始记录失败：{}", e.getMessage());
        }
    }

    /**
     * 监听周期回调：按配置间隔节流后写一条采样
     */
    public static void sample(Room room) {
        LiveStorage store = storage();
        if (store == null || room == null) {
            return;
        }
        String key = key(room);
        Long sessionId = SESSION_IDS.get(key);
        if (sessionId == null) {
            return;
        }
        long now = System.currentTimeMillis();
        Long last = LAST_SAMPLE_MS.get(key);
        if (last != null && now - last < store.getSampleIntervalMs()) {
            return;
        }
        LAST_SAMPLE_MS.put(key, now);
        try {
            Map<String, Long> stat = safeSnapshot(room);
            store.sample(sessionId, room.getId(),
                    intOf(stat.get(Room.STAT_ONLINE)),
                    stat.get(Room.STAT_TOTAL),
                    stat.get(Room.STAT_LIKE));
        } catch (Exception e) {
            log.warn("场次采样写入失败：{}", e.getMessage());
        }
    }

    /**
     * 下播 / 监听停止：结束场次
     */
    public static void close(Room room, String reason) {
        LiveStorage store = storage();
        if (store == null || room == null) {
            return;
        }
        String key = key(room);
        Long sessionId = SESSION_IDS.remove(key);
        LAST_SAMPLE_MS.remove(key);
        Map<String, Long> stat = safeSnapshot(room);
        try {
            if (sessionId != null) {
                store.closeSession(sessionId, intOf(stat.get(Room.STAT_ONLINE)), reason);
            }
            // 兜底：内存映射丢了（进程内重启监听器等）也要把库里该房间的进行中记录收尾
            store.closeOpenSessions(room.getId(), reason);
        } catch (Exception e) {
            log.warn("场次结束记录失败：{}", e.getMessage());
        }
    }

    /**
     * 录制产物落库；同一路径重复上报由 DAO 做覆盖更新
     */
    public static void recordFile(Room room, String path, long sizeBytes, long durationMs, String definition) {
        recordFile(room, 0L, path, sizeBytes, durationMs, definition);
    }

    /**
     * 录制产物落库，可显式指定场次。
     * <p>
     * 录制开始时就该把场次 id 抓下来传进来：大文件转码往往在「下播 → 场次收尾」之后才完成，
     * 那时内存里的当前场次已经清掉，只能靠房间最近一场兜底，绝不能把 session_id 写空，
     * 否则历史详情按场次查文件就查不到这段录像。
     *
     * @param sessionId 录制开始时的场次 id，未知传 0
     */
    public static void recordFile(Room room, long sessionId, String path, long sizeBytes,
                                  long durationMs, String definition) {
        LiveStorage store = storage();
        if (store == null || room == null) {
            return;
        }
        try {
            long id = resolveSessionId(store, room, sessionId);
            store.addRecordFile(id, room.getId(), path, sizeBytes, durationMs, definition);
        } catch (SQLException e) {
            log.warn("录制产物记录失败：{}", e.getMessage());
        }
    }

    /**
     * 转码成功：把原文件那条记录换成成品那条，避免同一段录像在历史里出现两条
     */
    public static void replaceFile(Room room, long sessionId, String oldPath, String newPath,
                                   long sizeBytes, long durationMs, String definition) {
        LiveStorage store = storage();
        if (store == null || room == null) {
            return;
        }
        try {
            long id = resolveSessionId(store, room, sessionId);
            store.replaceRecordFile(id, room.getId(), oldPath, newPath, sizeBytes, durationMs, definition);
        } catch (SQLException e) {
            log.warn("录制产物更新失败：{}", e.getMessage());
        }
    }

    /** 场次 id 归属：显式传入 > 内存当前场次 > 该房间最近一场 */
    private static long resolveSessionId(LiveStorage store, Room room, long explicit) throws SQLException {
        if (explicit > 0) {
            return explicit;
        }
        long current = currentSessionId(room);
        return current > 0 ? current : store.latestSessionId(room.getId());
    }

    /**
     * 当前房间正在记录的场次 id，没有则返回 0（供接口/调试使用）
     */
    public static long currentSessionId(Room room) {
        if (room == null) {
            return 0;
        }
        Long id = SESSION_IDS.get(key(room));
        return id == null ? 0 : id;
    }

    /**
     * 进程退出时关掉数据库（由关闭钩子/退出流程调用）
     */
    public static void shutdown() {
        SESSION_IDS.clear();
        LAST_SAMPLE_MS.clear();
        LiveStorage.shutdown();
        started = false;
        storage = null;
    }

    public static String key(Room room) {
        return platformOf(room) + ":" + room.getId();
    }

    private static String platformOf(Room room) {
        return room.getPlatform() == null ? null : room.getPlatform().getName();
    }

    private static Map<String, Long> safeSnapshot(Room room) {
        try {
            Map<String, Long> stat = room.getStatSnapshot();
            return stat == null ? java.util.Collections.<String, Long>emptyMap() : stat;
        } catch (Exception e) {
            log.debug("获取房间统计快照失败：{}", e.getMessage());
            return java.util.Collections.emptyMap();
        }
    }

    private static Integer intOf(Long value) {
        if (value == null) {
            return null;
        }
        if (value > Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        return value.intValue();
    }
}
