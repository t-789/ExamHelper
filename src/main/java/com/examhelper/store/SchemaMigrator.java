package com.examhelper.store;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Set;

/**
 * SQLite schema 版本化迁移。v1 = 原型基线，v2 = 索引/地图/质检/看板扩展，
 * v3 = 质检来源与打回计数 + 用户/会话/邀请码/日额度/审计，
 * v4 = 任务停止标记与停止原因（用户主动部分完成）。
 * 迁移在单事务内完成；失败回滚并拒绝启动，避免半迁移状态。
 */
public final class SchemaMigrator {

    public static final int TARGET_VERSION = 4;

    private SchemaMigrator() {
    }

    public static void migrate(Connection conn, Path dbFile) throws SQLException {
        int version = userVersion(conn);
        if (version >= TARGET_VERSION) {
            return;
        }
        if (tableExists(conn, "course")) {
            backup(dbFile, version);
        }
        boolean originalAutoCommit = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try {
            addColumn(conn, "document", "header_footer_lines", "INTEGER NOT NULL DEFAULT 0");
            addColumn(conn, "document", "duplicate_pages", "INTEGER NOT NULL DEFAULT 0");
            addColumn(conn, "chunk", "loc_kind", "TEXT NOT NULL DEFAULT 'PAGE'");
            addColumn(conn, "task", "invite_code", "TEXT");
            addColumn(conn, "task", "depth", "TEXT");
            addColumn(conn, "task", "need_practice", "INTEGER NOT NULL DEFAULT 0");
            addColumn(conn, "task", "scope_json", "TEXT");
            addColumn(conn, "task", "tokens_used", "INTEGER NOT NULL DEFAULT 0");
            addColumn(conn, "agent_trace", "chapter", "TEXT");
            addColumn(conn, "agent_trace", "success", "INTEGER NOT NULL DEFAULT 1");
            addColumn(conn, "agent_trace", "error_code", "TEXT");
            addColumn(conn, "agent_trace", "request_id", "TEXT");
            createTables(conn);
            backfillLocKind(conn);
            createIndexes(conn);
            migrateToV3(conn);
            migrateToV4(conn);
            try (Statement st = conn.createStatement()) {
                st.execute("PRAGMA user_version=" + TARGET_VERSION);
            }
            conn.commit();
        } catch (Exception e) {
            try {
                conn.rollback();
            } catch (SQLException ignored) {
                // 回滚失败时保留原始异常
            }
            throw new SQLException("schema 迁移失败（已回滚）: " + e.getMessage(), e);
        } finally {
            conn.setAutoCommit(originalAutoCommit);
        }
    }

    /** v3：质检来源/打回计数，以及用户体系与额度快表。全部幂等，可在 v2 库上重复执行。 */
    private static void migrateToV3(Connection conn) throws SQLException {
        addColumn(conn, "review_finding", "source", "TEXT NOT NULL DEFAULT 'RULE'");
        addColumn(conn, "task", "rewrite_count", "INTEGER NOT NULL DEFAULT 0");
        addColumn(conn, "section", "reviewed", "INTEGER NOT NULL DEFAULT 0");
        addColumn(conn, "section", "rewritten", "INTEGER NOT NULL DEFAULT 0");
        addColumn(conn, "course", "user_id", "TEXT");
        addColumn(conn, "task", "user_id", "TEXT");
        addColumn(conn, "agent_trace", "user_id", "TEXT");
        addColumn(conn, "invite", "bonus_tokens", "INTEGER NOT NULL DEFAULT 0");
        addColumn(conn, "invite", "status", "TEXT NOT NULL DEFAULT 'UNUSED'");
        addColumn(conn, "invite", "expires_at", "INTEGER");
        addColumn(conn, "invite", "created_by", "TEXT");
        addColumn(conn, "invite", "used_by", "TEXT");
        addColumn(conn, "invite", "used_at", "INTEGER");
        addColumn(conn, "invite", "code_hash", "TEXT");
        addColumn(conn, "invite", "batch_id", "TEXT");

        try (Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE IF NOT EXISTS user(
                      id TEXT PRIMARY KEY, username TEXT NOT NULL UNIQUE, display_name TEXT,
                      password_hash TEXT NOT NULL, role TEXT NOT NULL DEFAULT 'USER',
                      status TEXT NOT NULL DEFAULT 'ACTIVE',
                      daily_budget_tokens INTEGER NOT NULL DEFAULT 0,
                      bonus_tokens INTEGER NOT NULL DEFAULT 0, invite_code TEXT,
                      created_at INTEGER NOT NULL, last_login_at INTEGER, last_login_ip_hash TEXT,
                      failed_login_count INTEGER NOT NULL DEFAULT 0, locked_until INTEGER)""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS session(
                      id_hash TEXT PRIMARY KEY, user_id TEXT NOT NULL, created_at INTEGER,
                      last_seen_at INTEGER, expires_at INTEGER,
                      revoked INTEGER NOT NULL DEFAULT 0, user_agent_hash TEXT, ip_hash TEXT)""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS user_daily_usage(
                      user_id TEXT NOT NULL, usage_date TEXT NOT NULL,
                      prompt_tokens INTEGER NOT NULL DEFAULT 0,
                      cache_hit_tokens INTEGER NOT NULL DEFAULT 0,
                      completion_tokens INTEGER NOT NULL DEFAULT 0,
                      used_tokens INTEGER NOT NULL DEFAULT 0,
                      estimated_tokens INTEGER NOT NULL DEFAULT 0,
                      calls INTEGER NOT NULL DEFAULT 0, reset_at INTEGER, updated_at INTEGER,
                      PRIMARY KEY(user_id, usage_date))""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS admin_audit(
                      id TEXT PRIMARY KEY, admin_user_id TEXT NOT NULL, action TEXT NOT NULL,
                      target_type TEXT, target_id TEXT, detail_json TEXT, ip_hash TEXT,
                      created_at INTEGER)""");
            st.execute("""
                    UPDATE invite SET bonus_tokens = daily_token_limit
                    WHERE bonus_tokens = 0 AND daily_token_limit IS NOT NULL AND daily_token_limit > 0""");
            st.execute("UPDATE invite SET status='UNUSED' WHERE status IS NULL OR status=''");
            st.execute("CREATE INDEX IF NOT EXISTS idx_user_role_status ON user(role, status)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_user_created ON user(created_at)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_session_user ON session(user_id, revoked)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_session_expires ON session(expires_at)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_usage_date ON user_daily_usage(usage_date)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_audit_admin ON admin_audit(admin_user_id, created_at)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_audit_target ON admin_audit(target_type, target_id)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_invite_status ON invite(status, expires_at)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_invite_created_by ON invite(created_by)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_invite_batch ON invite(batch_id)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_trace_user ON agent_trace(user_id, created_at)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_task_user ON task(user_id, created_at)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_course_user ON course(user_id)");
        }
    }

    /** v4：任务停止标记与唯一停止原因；全部幂等，可在 v3 库上重复执行。 */
    private static void migrateToV4(Connection conn) throws SQLException {
        addColumn(conn, "task", "cancel_requested", "INTEGER NOT NULL DEFAULT 0");
        addColumn(conn, "task", "stop_reason", "TEXT");
    }

    private static int userVersion(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA user_version")) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private static boolean tableExists(Connection conn, String table) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT name FROM sqlite_master WHERE type='table' AND name=?")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static void backup(Path dbFile, int version) throws SQLException {
        if (dbFile == null || !Files.exists(dbFile)) {
            return;
        }
        Path backup = dbFile.resolveSibling(dbFile.getFileName() + ".bak." + version);
        try {
            if (!Files.exists(backup)) {
                Files.copy(dbFile, backup, StandardCopyOption.COPY_ATTRIBUTES);
            }
        } catch (Exception e) {
            throw new SQLException("迁移前备份失败: " + backup, e);
        }
    }

    private static void addColumn(Connection conn, String table, String column, String ddl)
            throws SQLException {
        if (columns(conn, table).contains(column)) {
            return;
        }
        try (Statement st = conn.createStatement()) {
            st.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + ddl);
        }
    }

    private static Set<String> columns(Connection conn, String table) throws SQLException {
        Set<String> names = new HashSet<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                names.add(rs.getString("name"));
            }
        }
        return names;
    }

    private static void createTables(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE IF NOT EXISTS chunk_index(
                      chunk_id TEXT PRIMARY KEY, summary TEXT, knowledge_points TEXT,
                      priority TEXT, source TEXT DEFAULT 'RULE', indexed_at INTEGER)""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS knowledge_map(
                      course_id TEXT NOT NULL, version INTEGER NOT NULL, tree_json TEXT,
                      source TEXT DEFAULT 'RULE', chunk_count INTEGER DEFAULT 0,
                      est_tokens INTEGER DEFAULT 0, created_at INTEGER,
                      PRIMARY KEY(course_id, version))""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS exam_blueprint(
                      course_id TEXT PRIMARY KEY, items_json TEXT, created_at INTEGER)""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS section_memory(
                      task_id TEXT NOT NULL, chapter TEXT NOT NULL, memory_json TEXT,
                      created_at INTEGER, PRIMARY KEY(task_id, chapter))""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS review_finding(
                      id TEXT PRIMARY KEY, task_id TEXT NOT NULL, chapter TEXT, rule TEXT,
                      severity TEXT, slot TEXT, message TEXT,
                      resolved INTEGER DEFAULT 0, created_at INTEGER)""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS task_event(
                      id INTEGER PRIMARY KEY AUTOINCREMENT, task_id TEXT, phase TEXT, status TEXT,
                      message TEXT, latency_ms INTEGER DEFAULT 0, created_at INTEGER)""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS import_job(
                      id TEXT PRIMARY KEY, course_id TEXT NOT NULL, phase TEXT, status TEXT,
                      total INTEGER DEFAULT 0, done INTEGER DEFAULT 0, failed INTEGER DEFAULT 0,
                      started_at INTEGER, finished_at INTEGER, error TEXT)""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS invite(
                      code TEXT PRIMARY KEY, daily_token_limit INTEGER DEFAULT 0,
                      used_today INTEGER DEFAULT 0, date TEXT, created_at INTEGER)""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS baseline(
                      course_id TEXT NOT NULL, basis TEXT NOT NULL, tokens INTEGER DEFAULT 0,
                      coef REAL DEFAULT 0, method TEXT, updated_at INTEGER,
                      PRIMARY KEY(course_id, basis))""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS feedback(
                      id TEXT PRIMARY KEY, task_id TEXT NOT NULL, rating INTEGER,
                      comment TEXT, created_at INTEGER)""");
        }
    }

    private static void backfillLocKind(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("""
                    UPDATE chunk SET loc_kind = CASE
                      WHEN (SELECT lower(d.ext) FROM document d WHERE d.id = chunk.document_id)
                           IN ('ppt','pptx') THEN 'SLIDE'
                      WHEN (SELECT lower(d.ext) FROM document d WHERE d.id = chunk.document_id)
                           = 'pdf' THEN 'PAGE'
                      ELSE 'PARAGRAPH' END
                    WHERE loc_kind IS NULL OR loc_kind = 'PAGE'""");
        }
    }

    private static void createIndexes(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE INDEX IF NOT EXISTS idx_chunk_course ON chunk(course_id)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_chunk_document ON chunk(document_id)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_trace_task ON agent_trace(task_id)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_finding_task ON review_finding(task_id)");
        }
    }
}