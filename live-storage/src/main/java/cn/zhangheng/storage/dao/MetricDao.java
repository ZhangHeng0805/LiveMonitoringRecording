package cn.zhangheng.storage.dao;

import cn.zhangheng.storage.SqliteDb;
import cn.zhangheng.storage.bean.MetricPoint;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: metric_sample 表读写
 */
public class MetricDao {

    private final SqliteDb db;

    public MetricDao(SqliteDb db) {
        this.db = db;
    }

    public void insert(MetricPoint p) throws SQLException {
        db.execute(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO metric_sample(session_id, room_id, ts, online, total_view, like_count)"
                            + " VALUES(?,?,?,?,?,?)")) {
                ps.setLong(1, p.getSessionId());
                ps.setString(2, p.getRoomId());
                ps.setLong(3, p.getTs());
                setNullableInt(ps, 4, p.getOnline());
                setNullableLong(ps, 5, p.getTotalView());
                setNullableLong(ps, 6, p.getLikeCount());
                ps.executeUpdate();
            }
            return null;
        });
    }

    /**
     * 按时间正序返回场次内的采样点；limit<=0 表示不限
     */
    public List<MetricPoint> listBySession(long sessionId, int limit) throws SQLException {
        return db.execute(conn -> {
            String sql = "SELECT id, session_id, room_id, ts, online, total_view, like_count"
                    + " FROM metric_sample WHERE session_id = ? ORDER BY ts";
            if (limit > 0) {
                sql += " LIMIT " + limit;
            }
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, sessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    List<MetricPoint> list = new ArrayList<>();
                    while (rs.next()) {
                        MetricPoint m = new MetricPoint();
                        m.setId(rs.getLong("id"));
                        m.setSessionId(rs.getLong("session_id"));
                        m.setRoomId(rs.getString("room_id"));
                        m.setTs(rs.getLong("ts"));
                        int online = rs.getInt("online");
                        m.setOnline(rs.wasNull() ? null : online);
                        long total = rs.getLong("total_view");
                        m.setTotalView(rs.wasNull() ? null : total);
                        long like = rs.getLong("like_count");
                        m.setLikeCount(rs.wasNull() ? null : like);
                        list.add(m);
                    }
                    return list;
                }
            }
        });
    }

    /** 清掉过期采样点，返回删除行数 */
    public int deleteBefore(long ts) throws SQLException {
        return db.execute(conn -> {
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM metric_sample WHERE ts < ?")) {
                ps.setLong(1, ts);
                return ps.executeUpdate();
            }
        });
    }

    public long countBySession(long sessionId) throws SQLException {
        return db.execute(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(*) FROM metric_sample WHERE session_id = ?")) {
                ps.setLong(1, sessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : 0L;
                }
            }
        });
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
