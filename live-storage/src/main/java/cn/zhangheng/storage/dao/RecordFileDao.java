package cn.zhangheng.storage.dao;

import cn.zhangheng.storage.SqliteDb;
import cn.zhangheng.storage.bean.RecordFileInfo;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: record_file 表读写
 */
public class RecordFileDao {

    private final SqliteDb db;

    public RecordFileDao(SqliteDb db) {
        this.db = db;
    }

    /**
     * 同一路径重复上报（转码前后两次回调）时覆盖更新，不产生重复行
     */
    public void upsert(RecordFileInfo f) throws SQLException {
        db.execute(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO record_file(session_id, room_id, file_path, file_name, size_bytes,"
                            + " duration_ms, definition, created_at) VALUES(?,?,?,?,?,?,?,?)"
                            + " ON CONFLICT(file_path) DO UPDATE SET session_id = excluded.session_id,"
                            + " size_bytes = excluded.size_bytes, duration_ms = excluded.duration_ms,"
                            + " definition = excluded.definition")) {
                if (f.getSessionId() == null) {
                    ps.setNull(1, java.sql.Types.BIGINT);
                } else {
                    ps.setLong(1, f.getSessionId());
                }
                ps.setString(2, f.getRoomId());
                ps.setString(3, f.getFilePath());
                ps.setString(4, f.getFileName());
                if (f.getSizeBytes() == null) {
                    ps.setNull(5, java.sql.Types.BIGINT);
                } else {
                    ps.setLong(5, f.getSizeBytes());
                }
                if (f.getDurationMs() == null) {
                    ps.setNull(6, java.sql.Types.BIGINT);
                } else {
                    ps.setLong(6, f.getDurationMs());
                }
                ps.setString(7, f.getDefinition());
                ps.setLong(8, f.getCreatedAt());
                ps.executeUpdate();
            }
            return null;
        });
    }

    /**
     * 该路径是否已记录：转码前后两次上报同一段录像时，避免重复累加场次的文件数与体积
     */
    public boolean exists(String filePath) throws SQLException {
        return db.execute(conn -> {
            try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM record_file WHERE file_path = ? LIMIT 1")) {
                ps.setString(1, filePath);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        });
    }

    /**
     * 删除某路径的记录：转码成功后要把「原文件」那条换成「成品」那条，
     * 保证同一段录像在历史里只有一条
     */
    public boolean deleteByPath(String filePath) throws SQLException {
        if (filePath == null || filePath.isEmpty()) {
            return false;
        }
        return db.execute(conn -> {
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM record_file WHERE file_path = ?")) {
                ps.setString(1, filePath);
                return ps.executeUpdate() > 0;
            }
        });
    }

    /** 未归属任何场次的录制文件：转码在「下播收尾」之后才结束时会产生 */
    public List<RecordFileInfo> listOrphans() throws SQLException {
        return db.execute(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, session_id, room_id, file_path, file_name, size_bytes, duration_ms,"
                            + " definition, created_at FROM record_file WHERE session_id IS NULL ORDER BY id")) {
                try (ResultSet rs = ps.executeQuery()) {
                    List<RecordFileInfo> list = new ArrayList<>();
                    while (rs.next()) {
                        list.add(map(rs));
                    }
                    return list;
                }
            }
        });
    }

    /** 把一条录制文件挂到指定场次上 */
    public void attachSession(long id, long sessionId) throws SQLException {
        db.execute(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE record_file SET session_id = ? WHERE id = ? AND session_id IS NULL")) {
                ps.setLong(1, sessionId);
                ps.setLong(2, id);
                ps.executeUpdate();
            }
            return null;
        });
    }

    public List<RecordFileInfo> listBySession(long sessionId) throws SQLException {        return db.execute(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, session_id, room_id, file_path, file_name, size_bytes, duration_ms,"
                            + " definition, created_at FROM record_file WHERE session_id = ? ORDER BY created_at")) {
                ps.setLong(1, sessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    List<RecordFileInfo> list = new ArrayList<>();
                    while (rs.next()) {
                        list.add(map(rs));
                    }
                    return list;
                }
            }
        });
    }

    public List<RecordFileInfo> listRecent(String roomId, int limit) throws SQLException {
        return db.execute(conn -> {
            StringBuilder sql = new StringBuilder("SELECT id, session_id, room_id, file_path, file_name, size_bytes,"
                    + " duration_ms, definition, created_at FROM record_file WHERE 1=1");
            if (roomId != null && !roomId.isEmpty()) {
                sql.append(" AND room_id = ?");
            }
            sql.append(" ORDER BY created_at DESC LIMIT ?");
            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                int idx = 1;
                if (roomId != null && !roomId.isEmpty()) {
                    ps.setString(idx++, roomId);
                }
                ps.setInt(idx, limit <= 0 ? 50 : limit);
                try (ResultSet rs = ps.executeQuery()) {
                    List<RecordFileInfo> list = new ArrayList<>();
                    while (rs.next()) {
                        list.add(map(rs));
                    }
                    return list;
                }
            }
        });
    }

    private static RecordFileInfo map(ResultSet rs) throws SQLException {
        RecordFileInfo f = new RecordFileInfo();
        f.setId(rs.getLong("id"));
        long sessionId = rs.getLong("session_id");
        f.setSessionId(rs.wasNull() ? null : sessionId);
        f.setRoomId(rs.getString("room_id"));
        f.setFilePath(rs.getString("file_path"));
        f.setFileName(rs.getString("file_name"));
        long size = rs.getLong("size_bytes");
        f.setSizeBytes(rs.wasNull() ? null : size);
        long duration = rs.getLong("duration_ms");
        f.setDurationMs(rs.wasNull() ? null : duration);
        f.setDefinition(rs.getString("definition"));
        f.setCreatedAt(rs.getLong("created_at"));
        return f;
    }
}
