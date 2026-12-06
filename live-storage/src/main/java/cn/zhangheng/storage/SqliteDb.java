package cn.zhangheng.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.locks.ReentrantLock;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: SQLite 单连接封装。
 * <p>
 * 为什么是单连接 + 公平锁：本场景写入频率极低（每房间每个监听周期一行），
 * SQLite 本身也把写操作串行化；多连接反而要处理 SQLITE_BUSY 重试。
 * 用一把公平锁把所有读写排队，读写都不会互相饿死，且省掉连接池的复杂度。
 * 读操作都很短（走索引、按 session 取），排队带来的延迟可以忽略。
 */
public class SqliteDb implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(SqliteDb.class);

    /** 建表语句集中在这里，IF NOT EXISTS 保证老库原地升级 */
    private static final String[] SCHEMA = {
            "CREATE TABLE IF NOT EXISTS live_session (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "room_id TEXT NOT NULL," +
                    "platform TEXT," +
                    "room_name TEXT," +
                    "title TEXT," +
                    "started_at INTEGER NOT NULL," +
                    "ended_at INTEGER," +
                    "duration_sec INTEGER," +
                    "peak_online INTEGER," +
                    "last_online INTEGER," +
                    "total_view INTEGER," +
                    "like_count INTEGER," +
                    "record_count INTEGER NOT NULL DEFAULT 0," +
                    "record_bytes INTEGER NOT NULL DEFAULT 0," +
                    "close_reason TEXT" +
                    ")",
            "CREATE INDEX IF NOT EXISTS idx_session_start ON live_session(started_at DESC)",
            "CREATE INDEX IF NOT EXISTS idx_session_room ON live_session(room_id, started_at DESC)",

            "CREATE TABLE IF NOT EXISTS metric_sample (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "session_id INTEGER NOT NULL," +
                    "room_id TEXT NOT NULL," +
                    "ts INTEGER NOT NULL," +
                    "online INTEGER," +
                    "total_view INTEGER," +
                    "like_count INTEGER" +
                    ")",
            "CREATE INDEX IF NOT EXISTS idx_metric_session ON metric_sample(session_id, ts)",
            "CREATE INDEX IF NOT EXISTS idx_metric_ts ON metric_sample(ts)",

            "CREATE TABLE IF NOT EXISTS record_file (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "session_id INTEGER," +
                    "room_id TEXT NOT NULL," +
                    "file_path TEXT NOT NULL," +
                    "file_name TEXT," +
                    "size_bytes INTEGER," +
                    "duration_ms INTEGER," +
                    "definition TEXT," +
                    "created_at INTEGER NOT NULL" +
                    ")",
            "CREATE INDEX IF NOT EXISTS idx_record_session ON record_file(session_id)",
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_record_path ON record_file(file_path)",

            "CREATE TABLE IF NOT EXISTS alert_log (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "ts INTEGER NOT NULL," +
                    "level TEXT," +
                    "category TEXT," +
                    "source TEXT," +
                    "code TEXT," +
                    "title TEXT," +
                    "content TEXT," +
                    "channels TEXT," +
                    "success INTEGER NOT NULL DEFAULT 0" +
                    ")",
            "CREATE INDEX IF NOT EXISTS idx_alert_ts ON alert_log(ts DESC)",
            "CREATE INDEX IF NOT EXISTS idx_alert_level ON alert_log(level, ts DESC)"
    };

    private final File file;
    private final int busyTimeoutMs;
    private final ReentrantLock lock = new ReentrantLock(true);

    private Connection connection;
    private volatile boolean closed = false;

    public SqliteDb(File file, int busyTimeoutMs) {
        this.file = file;
        this.busyTimeoutMs = busyTimeoutMs <= 0 ? 5000 : busyTimeoutMs;
    }

    public File getFile() {
        return file;
    }

    /**
     * 打开连接并建表；重复调用无副作用
     */
    public synchronized void init() throws SQLException {
        if (closed) {
            throw new SQLException("数据库已关闭：" + file);
        }
        if (file.getParentFile() != null && !file.getParentFile().exists() && !file.getParentFile().mkdirs()) {
            log.warn("创建数据库目录失败：{}", file.getParentFile());
        }
        if (connection == null || connection.isClosed()) {
            try {
                Class.forName("org.sqlite.JDBC");
            } catch (ClassNotFoundException e) {
                throw new SQLException("SQLite 驱动缺失：org.sqlite.JDBC", e);
            }
            connection = DriverManager.getConnection("jdbc:sqlite:" + file.getAbsolutePath());
            applyPragma();
            createSchema();
            log.info("存储库就绪：{}", file.getAbsolutePath());
        }
    }

    private void applyPragma() throws SQLException {
        // WAL：读写互不阻塞，进程被杀也不会把库写坏；NORMAL 同步在 WAL 下已足够安全
        try (Statement st = connection.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA synchronous=NORMAL");
            st.execute("PRAGMA busy_timeout=" + busyTimeoutMs);
            st.execute("PRAGMA temp_store=MEMORY");
        }
    }

    private void createSchema() throws SQLException {
        try (Statement st = connection.createStatement()) {
            for (String sql : SCHEMA) {
                st.execute(sql);
            }
        }
    }

    /**
     * 在锁内执行一段 SQL，自动处理连接失效后的一次重建
     */
    public <T> T execute(SqlWork<T> work) throws SQLException {
        lock.lock();
        try {
            ensureConnection();
            return work.run(connection);
        } catch (SQLException e) {
            // 连接被外部原因关掉（休眠恢复、文件被移动等）时重开一次再试
            if (e.getMessage() != null && e.getMessage().toLowerCase().contains("closed")) {
                closeQuietly();
                ensureConnection();
                return work.run(connection);
            }
            throw e;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 事务：整块提交或回滚
     */
    public <T> T transaction(SqlWork<T> work) throws SQLException {
        lock.lock();
        try {
            ensureConnection();
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                T result = work.run(connection);
                connection.commit();
                return result;
            } catch (Exception e) {
                try {
                    connection.rollback();
                } catch (SQLException ignore) {
                }
                if (e instanceof SQLException) {
                    throw (SQLException) e;
                }
                throw new SQLException(e);
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } finally {
            lock.unlock();
        }
    }

    private void ensureConnection() throws SQLException {
        if (closed) {
            throw new SQLException("数据库已关闭：" + file);
        }
        if (connection == null || connection.isClosed()) {
            synchronized (this) {
                if (connection == null || connection.isClosed()) {
                    try {
                        Class.forName("org.sqlite.JDBC");
                    } catch (ClassNotFoundException e) {
                        throw new SQLException("SQLite 驱动缺失：org.sqlite.JDBC", e);
                    }
                    connection = DriverManager.getConnection("jdbc:sqlite:" + file.getAbsolutePath());
                    applyPragma();
                    createSchema();
                }
            }
        }
    }

    private void closeQuietly() {
        if (connection != null) {
            try {
                connection.close();
            } catch (SQLException ignored) {
            }
            connection = null;
        }
    }

    @Override
    public void close() {
        lock.lock();
        try {
            closed = true;
            closeQuietly();
        } finally {
            lock.unlock();
        }
    }

    /**
     * 一段需要连接的工作单元
     */
    public interface SqlWork<T> {
        T run(Connection connection) throws SQLException;
    }
}
