package cn.zhangheng.storage.dao;

import cn.zhangheng.storage.SqliteDb;
import cn.zhangheng.storage.bean.LiveSession;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: live_session 表读写
 */
public class SessionDao {

    private static final String COLUMNS = "id, room_id, platform, room_name, title, started_at, ended_at,"
            + " duration_sec, peak_online, last_online, total_view, like_count, record_count, record_bytes, close_reason";

    private final SqliteDb db;

    public SessionDao(SqliteDb db) {
        this.db = db;
    }

    public long insert(LiveSession s) throws SQLException {
        return db.execute(conn -> {
            String sql = "INSERT INTO live_session(room_id, platform, room_name, title, started_at,"
                    + " peak_online, last_online, total_view, like_count) VALUES(?,?,?,?,?,?,?,?,?)";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, s.getRoomId());
                ps.setString(2, s.getPlatform());
                ps.setString(3, s.getRoomName());
                ps.setString(4, s.getTitle());
                ps.setLong(5, s.getStartedAt());
                setNullableInt(ps, 6, s.getPeakOnline());
                setNullableInt(ps, 7, s.getLastOnline());
                setNullableLong(ps, 8, s.getTotalView());
                setNullableLong(ps, 9, s.getLikeCount());
                ps.executeUpdate();
            }
            // sqlite-jdbc 的 getGeneratedKeys 未实现，改用 last_insert_rowid()（同一连接内有效）
            try (PreparedStatement pk = conn.prepareStatement("SELECT last_insert_rowid()");
                 ResultSet keys = pk.executeQuery()) {
                if (keys.next()) {
                    return keys.getLong(1);
                }
            }
            throw new SQLException("写入场次失败，未返回主键");
        });
    }

    /**
     * 采样时顺带刷新场次聚合值：最高在线取历史最大值，累计观看/点赞取最新
     */
    public void updateProgress(long id, Integer online, Long totalView, Long likeCount) throws SQLException {
        db.execute(conn -> {
            String sql = "UPDATE live_session SET last_online = COALESCE(?, last_online),"
                    + " total_view = COALESCE(?, total_view), like_count = COALESCE(?, like_count),"
                    + " peak_online = CASE WHEN ? IS NULL THEN peak_online"
                    + " WHEN peak_online IS NULL OR ? > peak_online THEN ? ELSE peak_online END"
                    + " WHERE id = ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                setNullableInt(ps, 1, online);
                setNullableLong(ps, 2, totalView);
                setNullableLong(ps, 3, likeCount);
                setNullableInt(ps, 4, online);
                setNullableInt(ps, 5, online);
                setNullableInt(ps, 6, online);
                ps.setLong(7, id);
                ps.executeUpdate();
            }
            return null;
        });
    }

    public void close(long id, long endedAt, Integer lastOnline, String reason) throws SQLException {
        db.execute(conn -> {
            String sql = "UPDATE live_session SET ended_at = ?, duration_sec = MAX(0, (? - started_at) / 1000),"
                    + " last_online = COALESCE(?, last_online), close_reason = ? WHERE id = ? AND ended_at IS NULL";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, endedAt);
                ps.setLong(2, endedAt);
                setNullableInt(ps, 3, lastOnline);
                ps.setString(4, reason);
                ps.setLong(5, id);
                ps.executeUpdate();
            }
            return null;
        });
    }

    /**
     * 最后一次采样时间：进程崩溃后补结束时间用，避免把时长算到重启那一刻
     */
    public Long findLastSampleTs(long sessionId) throws SQLException {
        return db.execute(conn -> {
            try (PreparedStatement ps = conn.prepareStatement("SELECT MAX(ts) FROM metric_sample WHERE session_id = ?")) {
                ps.setLong(1, sessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        long v = rs.getLong(1);
                        return rs.wasNull() ? null : v;
                    }
                }
            }
            return null;
        });
    }

    public LiveSession findById(long id) throws SQLException {
        return db.execute(conn -> {
            try (PreparedStatement ps = conn.prepareStatement("SELECT " + COLUMNS + " FROM live_session WHERE id = ?")) {
                ps.setLong(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? map(rs) : null;
                }
            }
        });
    }

    /**
     * 该房间仍未结束的场次（正常最多一条）
     */
    public List<Long> findOpenSessions(String roomId) throws SQLException {
        return db.execute(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id FROM live_session WHERE room_id = ? AND ended_at IS NULL ORDER BY started_at")) {
                ps.setString(1, roomId);
                try (ResultSet rs = ps.executeQuery()) {
                    List<Long> ids = new ArrayList<>();
                    while (rs.next()) {
                        ids.add(rs.getLong(1));
                    }
                    return ids;
                }
            }
        });
    }

    /** 所有未结束场次（启动时清理崩溃残留） */
    public List<Long> findAllOpenSessions() throws SQLException {
        return db.execute(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id FROM live_session WHERE ended_at IS NULL ORDER BY started_at");
                 ResultSet rs = ps.executeQuery()) {
                List<Long> ids = new ArrayList<>();
                while (rs.next()) {
                    ids.add(rs.getLong(1));
                }
                return ids;
            }
        });
    }

    public List<LiveSession> list(String roomId, String platform, String keyword,
                                  long from, long to, int limit, int offset)
            throws SQLException {
        return db.execute(conn -> {
            StringBuilder sql = new StringBuilder("SELECT " + COLUMNS + " FROM live_session WHERE 1=1");
            List<Object> args = new ArrayList<>();
            if (roomId != null && !roomId.isEmpty()) {
                sql.append(" AND room_id = ?");
                args.add(roomId);
            }
            if (platform != null && !platform.isEmpty()) {
                sql.append(" AND platform = ?");
                args.add(platform);
            }
            appendKeyword(sql, args, keyword);
            if (from > 0) {
                sql.append(" AND started_at >= ?");
                args.add(from);
            }
            if (to > 0) {
                sql.append(" AND started_at <= ?");
                args.add(to);
            }
            sql.append(" ORDER BY started_at DESC LIMIT ? OFFSET ?");
            args.add(limit <= 0 ? 100 : limit);
            args.add(Math.max(0, offset));
            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                for (int i = 0; i < args.size(); i++) {
                    Object v = args.get(i);
                    if (v instanceof Long) {
                        ps.setLong(i + 1, (Long) v);
                    } else {
                        ps.setString(i + 1, String.valueOf(v));
                    }
                }
                try (ResultSet rs = ps.executeQuery()) {
                    List<LiveSession> list = new ArrayList<>();
                    while (rs.next()) {
                        list.add(map(rs));
                    }
                    return list;
                }
            }
        });
    }

    public int count(String roomId, String platform, String keyword, long from, long to) throws SQLException {
        return db.execute(conn -> {
            StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM live_session WHERE 1=1");
            List<Object> args = new ArrayList<>();
            if (roomId != null && !roomId.isEmpty()) {
                sql.append(" AND room_id = ?");
                args.add(roomId);
            }
            if (platform != null && !platform.isEmpty()) {
                sql.append(" AND platform = ?");
                args.add(platform);
            }
            appendKeyword(sql, args, keyword);
            if (from > 0) {
                sql.append(" AND started_at >= ?");
                args.add(from);
            }
            if (to > 0) {
                sql.append(" AND started_at <= ?");
                args.add(to);
            }
            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                for (int i = 0; i < args.size(); i++) {
                    Object v = args.get(i);
                    if (v instanceof Long) {
                        ps.setLong(i + 1, (Long) v);
                    } else {
                        ps.setString(i + 1, String.valueOf(v));
                    }
                }
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getInt(1) : 0;
                }
            }
        });
    }

    /**
     * 关键词只匹配直播间名称、房间号和标题；% / _ 按普通字符处理，避免用户输入被当通配符
     */
    private static void appendKeyword(StringBuilder sql, List<Object> args, String keyword) {
        if (keyword == null) {
            return;
        }
        String k = keyword.trim();
        if (k.isEmpty()) {
            return;
        }
        String like = "%" + k.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        sql.append(" AND (room_name LIKE ? ESCAPE '\\' OR room_id LIKE ? ESCAPE '\\'"
                + " OR title LIKE ? ESCAPE '\\')");
        args.add(like);
        args.add(like);
        args.add(like);
    }

    /**
     * 汇总：场次数、总时长、录制总量、峰值、按平台分布、按天趋势。
     * 房间、平台、关键词与列表使用同一套条件，筛选后统计和图表不会和明细对不上。
     */
    public Map<String, Object> overview(String roomId, String platform, String keyword, long from, long to)
            throws SQLException {
        Map<String, Object> result = new LinkedHashMap<>();
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (roomId != null && !roomId.isEmpty()) {
            where.append(" AND room_id = ?");
            args.add(roomId);
        }
        if (platform != null && !platform.isEmpty()) {
            where.append(" AND platform = ?");
            args.add(platform);
        }
        appendKeyword(where, args, keyword);
        if (from > 0) {
            where.append(" AND started_at >= ?");
            args.add(from);
        }
        if (to > 0) {
            where.append(" AND started_at <= ?");
            args.add(to);
        }
        final String whereSql = where.toString();
        final List<Object> whereArgs = args;
        db.execute(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(*) AS cnt,"
                            + " SUM(COALESCE(duration_sec, (strftime('%s','now')*1000 - started_at) / 1000)) AS dur,"
                            + " SUM(COALESCE(record_bytes, 0)) AS bytes,"
                            + " MAX(peak_online) AS peak,"
                            + " SUM(COALESCE(record_count, 0)) AS files"
                            + " FROM live_session" + whereSql)) {
                bindArgs(ps, whereArgs);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        result.put("sessionCount", rs.getInt("cnt"));
                        result.put("totalDurationSec", (long) rs.getDouble("dur"));
                        result.put("totalRecordBytes", rs.getLong("bytes"));
                        result.put("peakOnline", rs.getInt("peak"));
                        result.put("recordFileCount", rs.getInt("files"));
                    }
                }
            }
            // 按平台拆分，前端可以画占比
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COALESCE(platform,'未知') AS p, COUNT(*) AS cnt,"
                            + " SUM(COALESCE(duration_sec,0)) AS dur FROM live_session" + whereSql
                            + " GROUP BY p ORDER BY cnt DESC")) {
                bindArgs(ps, whereArgs);
                try (ResultSet rs = ps.executeQuery()) {
                    List<Map<String, Object>> platforms = new ArrayList<>();
                    while (rs.next()) {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("platform", rs.getString("p"));
                        item.put("sessionCount", rs.getInt("cnt"));
                        item.put("durationSec", rs.getLong("dur"));
                        platforms.add(item);
                    }
                    result.put("platforms", platforms);
                }
            }
            // 按天趋势
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT strftime('%Y-%m-%d', started_at/1000, 'unixepoch', 'localtime') AS d,"
                            + " COUNT(*) AS cnt, SUM(COALESCE(duration_sec,0)) AS dur FROM live_session" + whereSql
                            + " GROUP BY d ORDER BY d")) {
                bindArgs(ps, whereArgs);
                try (ResultSet rs = ps.executeQuery()) {
                    List<Map<String, Object>> days = new ArrayList<>();
                    while (rs.next()) {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("date", rs.getString("d"));
                        item.put("sessionCount", rs.getInt("cnt"));
                        item.put("durationSec", rs.getLong("dur"));
                        days.add(item);
                    }
                    result.put("days", days);
                }
            }
            return null;
        });
        return result;
    }

    /** 该房间最近一场（含已结束）：延迟收尾的录制产物用它归属 */
    public long findLatestIdByRoom(String roomId) throws SQLException {
        if (roomId == null || roomId.isEmpty()) {
            return 0L;
        }
        return db.execute(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id FROM live_session WHERE room_id = ? ORDER BY started_at DESC LIMIT 1")) {
                ps.setString(1, roomId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : 0L;
                }
            }
        });
    }

    /**
     * 某个时间点落在哪一场里：场次开始 <= ts，且（未结束 或 结束时间 + 宽限期 >= ts）。
     * 录制文件的 created_at 是「登记时间」，转码慢时会晚于场次结束，所以要给宽限期。
     */
    public long findSessionIdAt(String roomId, long ts, long graceMs) throws SQLException {
        if (roomId == null || roomId.isEmpty() || ts <= 0) {
            return 0L;
        }
        long grace = Math.max(0L, graceMs);
        return db.execute(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id FROM live_session WHERE room_id = ? AND started_at <= ?"
                            + " AND (ended_at IS NULL OR ended_at + ? >= ?) ORDER BY started_at DESC LIMIT 1")) {
                ps.setString(1, roomId);
                ps.setLong(2, ts);
                ps.setLong(3, grace);
                ps.setLong(4, ts);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : 0L;
                }
            }
        });
    }

    /** 录制完成后累加产物统计 */
    public void addRecordStat(long sessionId, long bytes) throws SQLException {        db.execute(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE live_session SET record_count = record_count + 1,"
                            + " record_bytes = record_bytes + ? WHERE id = ?")) {
                ps.setLong(1, Math.max(0, bytes));
                ps.setLong(2, sessionId);
                ps.executeUpdate();
            }
            return null;
        });
    }

    /** 房间下拉候选：最近出现过的房间 */
    public List<Map<String, Object>> listRooms(int limit) throws SQLException {
        return db.execute(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT room_id, platform, room_name, COUNT(*) AS cnt, MAX(started_at) AS last_at"
                            + " FROM live_session GROUP BY room_id, platform, room_name"
                            + " ORDER BY last_at DESC LIMIT ?")) {
                ps.setInt(1, limit <= 0 ? 50 : limit);
                try (ResultSet rs = ps.executeQuery()) {
                    List<Map<String, Object>> list = new ArrayList<>();
                    while (rs.next()) {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("roomId", rs.getString("room_id"));
                        item.put("platform", rs.getString("platform"));
                        item.put("roomName", rs.getString("room_name"));
                        item.put("sessionCount", rs.getInt("cnt"));
                        item.put("lastStartedAt", rs.getLong("last_at"));
                        list.add(item);
                    }
                    return list;
                }
            }
        });
    }

    private static void bindArgs(PreparedStatement ps, List<Object> args) throws SQLException {
        for (int i = 0; i < args.size(); i++) {
            Object v = args.get(i);
            if (v instanceof Long) {
                ps.setLong(i + 1, (Long) v);
            } else if (v instanceof Integer) {
                ps.setInt(i + 1, (Integer) v);
            } else {
                ps.setString(i + 1, String.valueOf(v));
            }
        }
    }

    private static LiveSession map(ResultSet rs) throws SQLException {
        LiveSession s = new LiveSession();
        s.setId(rs.getLong("id"));
        s.setRoomId(rs.getString("room_id"));
        s.setPlatform(rs.getString("platform"));
        s.setRoomName(rs.getString("room_name"));
        s.setTitle(rs.getString("title"));
        s.setStartedAt(rs.getLong("started_at"));
        long endedAt = rs.getLong("ended_at");
        s.setEndedAt(rs.wasNull() ? null : endedAt);
        long duration = rs.getLong("duration_sec");
        s.setDurationSec(rs.wasNull() ? null : duration);
        int peak = rs.getInt("peak_online");
        s.setPeakOnline(rs.wasNull() ? null : peak);
        int last = rs.getInt("last_online");
        s.setLastOnline(rs.wasNull() ? null : last);
        long total = rs.getLong("total_view");
        s.setTotalView(rs.wasNull() ? null : total);
        long like = rs.getLong("like_count");
        s.setLikeCount(rs.wasNull() ? null : like);
        s.setRecordCount(rs.getInt("record_count"));
        s.setRecordBytes(rs.getLong("record_bytes"));
        s.setCloseReason(rs.getString("close_reason"));
        return s;
    }

    private static void setNullableInt(PreparedStatement ps, int idx, Integer v) throws SQLException {
        if (v == null) {
            ps.setNull(idx, java.sql.Types.INTEGER);
        } else {
            ps.setInt(idx, v);
        }
    }

    private static void setNullableLong(PreparedStatement ps, int idx, Long v) throws SQLException {
        if (v == null) {
            ps.setNull(idx, java.sql.Types.BIGINT);
        } else {
            ps.setLong(idx, v);
        }
    }
}
