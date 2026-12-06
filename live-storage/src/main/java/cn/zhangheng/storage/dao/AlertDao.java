package cn.zhangheng.storage.dao;

import cn.zhangheng.storage.SqliteDb;
import cn.zhangheng.storage.bean.AlertRecord;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: alert_log 表读写：写入一条告警、按条件翻页查询、统计条数、清理过期记录
 */
public class AlertDao {

    private static final String COLUMNS = "id, ts, level, category, source, code, title, content, channels, success";

    private final SqliteDb db;

    public AlertDao(SqliteDb db) {
        this.db = db;
    }

    public long insert(AlertRecord r) throws SQLException {
        return db.execute(conn -> {
            String sql = "INSERT INTO alert_log(ts, level, category, source, code, title, content, channels, success)"
                    + " VALUES(?,?,?,?,?,?,?,?,?)";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, r.getTs() > 0 ? r.getTs() : System.currentTimeMillis());
                ps.setString(2, r.getLevel());
                ps.setString(3, r.getCategory());
                ps.setString(4, r.getSource());
                ps.setString(5, r.getCode());
                ps.setString(6, r.getTitle());
                ps.setString(7, r.getContent());
                ps.setString(8, r.getChannels());
                ps.setInt(9, r.isSuccess() ? 1 : 0);
                ps.executeUpdate();
            }
            try (PreparedStatement pk = conn.prepareStatement("SELECT last_insert_rowid()");
                 ResultSet keys = pk.executeQuery()) {
                if (keys.next()) {
                    return keys.getLong(1);
                }
            }
            throw new SQLException("写入告警失败，未返回主键");
        });
    }

    public List<AlertRecord> list(long from, long to, String level, String category, String keyword,
                                  int limit, int offset) throws SQLException {
        return db.execute(conn -> {
            StringBuilder sql = new StringBuilder("SELECT ").append(COLUMNS).append(" FROM alert_log WHERE 1=1");
            List<Object> args = new ArrayList<>();
            appendFilters(sql, args, from, to, level, category, keyword);
            sql.append(" ORDER BY ts DESC, id DESC LIMIT ? OFFSET ?");
            args.add(Math.max(1, limit));
            args.add(Math.max(0, offset));
            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                bind(ps, args);
                List<AlertRecord> list = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        list.add(map(rs));
                    }
                }
                return list;
            }
        });
    }

    public int count(long from, long to, String level, String category, String keyword) throws SQLException {
        return db.execute(conn -> {
            StringBuilder sql = new StringBuilder("SELECT COUNT(1) FROM alert_log WHERE 1=1");
            List<Object> args = new ArrayList<>();
            appendFilters(sql, args, from, to, level, category, keyword);
            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                bind(ps, args);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getInt(1) : 0;
                }
            }
        });
    }

    /**
     * 按级别统计，供历史页顶部小标签使用；分类、关键词筛选会影响计数
     */
    public java.util.Map<String, Integer> countByLevel(long from, long to, String category, String keyword) throws SQLException {
        return db.execute(conn -> {
            StringBuilder sql = new StringBuilder("SELECT level, COUNT(1) FROM alert_log WHERE 1=1");
            List<Object> args = new ArrayList<>();
            appendFilters(sql, args, from, to, null, category, keyword);
            sql.append(" GROUP BY level");
            java.util.Map<String, Integer> map = new java.util.LinkedHashMap<>();
            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                bind(ps, args);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        map.put(rs.getString(1), rs.getInt(2));
                    }
                }
            }
            return map;
        });
    }

    /**
     * 时间范围内出现过的分类，供历史页「全部类别」下拉框使用
     */
    public List<String> categories(long from, long to) throws SQLException {
        return db.execute(conn -> {
            StringBuilder sql = new StringBuilder("SELECT DISTINCT category FROM alert_log WHERE 1=1");
            List<Object> args = new ArrayList<>();
            if (from > 0) {
                sql.append(" AND ts >= ?");
                args.add(from);
            }
            if (to > 0) {
                sql.append(" AND ts <= ?");
                args.add(to);
            }
            sql.append(" AND category IS NOT NULL AND category <> '' ORDER BY category");
            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                bind(ps, args);
                List<String> list = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        list.add(rs.getString(1));
                    }
                }
                return list;
            }
        });
    }

    private static void appendFilters(StringBuilder sql, List<Object> args, long from, long to,
                                      String level, String category, String keyword) {
        if (from > 0) {
            sql.append(" AND ts >= ?");
            args.add(from);
        }
        if (to > 0) {
            sql.append(" AND ts <= ?");
            args.add(to);
        }
        if (level != null && !level.isEmpty()) {
            sql.append(" AND level = ?");
            args.add(level);
        }
        if (category != null && !category.isEmpty()) {
            sql.append(" AND category = ?");
            args.add(category);
        }
        String kw = keyword == null ? null : keyword.trim();
        if (kw != null && !kw.isEmpty()) {
            String like = "%" + escapeLike(kw) + "%";
            sql.append(" AND (title LIKE ? ESCAPE '\\' OR content LIKE ? ESCAPE '\\'"
                    + " OR source LIKE ? ESCAPE '\\' OR category LIKE ? ESCAPE '\\')");
            args.add(like);
            args.add(like);
            args.add(like);
            args.add(like);
        }
    }

    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static void bind(PreparedStatement ps, List<Object> args) throws SQLException {
        for (int i = 0; i < args.size(); i++) {
            ps.setObject(i + 1, args.get(i));
        }
    }

    public int deleteBefore(long cutoffTs) throws SQLException {
        return db.execute(conn -> {
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM alert_log WHERE ts < ?")) {
                ps.setLong(1, cutoffTs);
                return ps.executeUpdate();
            }
        });
    }

    /**
     * 把旧版分类名归一到「系统通知 / 监听通知 / 直播通知」，只改已知旧值，可重复执行。
     * 旧数据不迁移会导致历史页筛选「监听通知」时看不到原来的「监听事件」记录。
     */
    public int normalizeLegacyCategories() throws SQLException {
        return db.execute(conn -> {
            int changed = 0;
            try (java.sql.Statement st = conn.createStatement()) {
                changed += st.executeUpdate("UPDATE alert_log SET category='系统通知'"
                        + " WHERE category='录制健康' AND code LIKE 'disk-%'");
                changed += st.executeUpdate("UPDATE alert_log SET category='监听通知'"
                        + " WHERE category='录制健康'");
                changed += st.executeUpdate("UPDATE alert_log SET category='直播通知'"
                        + " WHERE category='直播事件'");
                changed += st.executeUpdate("UPDATE alert_log SET category='监听通知'"
                        + " WHERE category='监听事件'");
                changed += st.executeUpdate("UPDATE alert_log SET category='系统通知'"
                        + " WHERE category='系统'");
            }
            return changed;
        });
    }

    private AlertRecord map(ResultSet rs) throws SQLException {
        AlertRecord r = new AlertRecord();
        r.setId(rs.getLong("id"));
        r.setTs(rs.getLong("ts"));
        r.setLevel(rs.getString("level"));
        r.setCategory(rs.getString("category"));
        r.setSource(rs.getString("source"));
        r.setCode(rs.getString("code"));
        r.setTitle(rs.getString("title"));
        r.setContent(rs.getString("content"));
        r.setChannels(rs.getString("channels"));
        r.setSuccess(rs.getInt("success") == 1);
        return r;
    }
}
