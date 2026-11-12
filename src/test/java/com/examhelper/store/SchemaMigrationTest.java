package com.examhelper.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** v1 → v4 迁移：旧库可升级、列与索引齐全、重复执行幂等。 */
class SchemaMigrationTest {

    @TempDir
    Path dir;

    @Test
    void migratesV1ToV4AndBackfillsLocKind() throws Exception {
        Path dbFile = dir.resolve("examhelper.db");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
            createV1(conn);
            SchemaMigrator.migrate(conn, dbFile);

            assertEquals(4, userVersion(conn), "迁移后版本应为 4");
            assertTrue(hasColumn(conn, "document", "header_footer_lines"));
            assertTrue(hasColumn(conn, "document", "duplicate_pages"));
            assertTrue(hasColumn(conn, "chunk", "loc_kind"));
            assertTrue(hasColumn(conn, "task", "scope_json"));
            assertTrue(hasColumn(conn, "agent_trace", "request_id"));
            assertEquals("SLIDE", queryString(conn, "SELECT loc_kind FROM chunk WHERE id='k1'"));
            assertTrue(tableExists(conn, "chunk_index"));
            assertTrue(tableExists(conn, "knowledge_map"));
            assertTrue(tableExists(conn, "review_finding"));
            assertTrue(tableExists(conn, "baseline"));

            // v3：质检与用户体系
            assertTrue(hasColumn(conn, "review_finding", "source"));
            assertTrue(hasColumn(conn, "task", "rewrite_count"));
            assertTrue(hasColumn(conn, "section", "reviewed"));
            assertTrue(hasColumn(conn, "section", "rewritten"));
            assertTrue(hasColumn(conn, "course", "user_id"));
            assertTrue(hasColumn(conn, "task", "user_id"));
            assertTrue(hasColumn(conn, "agent_trace", "user_id"));
            assertTrue(hasColumn(conn, "invite", "bonus_tokens"));
            assertTrue(hasColumn(conn, "invite", "status"));
            assertTrue(hasColumn(conn, "invite", "expires_at"));
            assertTrue(tableExists(conn, "user"));
            assertTrue(tableExists(conn, "session"));
            assertTrue(tableExists(conn, "user_daily_usage"));
            assertTrue(tableExists(conn, "admin_audit"));

            SchemaMigrator.migrate(conn, dbFile);
            assertEquals(4, userVersion(conn), "重复迁移应幂等");
        }
        assertTrue(Files.exists(dir.resolve("examhelper.db.bak.0")), "迁移前应备份 v1 库");
    }

    private static void createV1(Connection conn) throws Exception {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE course(id TEXT PRIMARY KEY, name TEXT, type TEXT, created_at INTEGER)");
            st.execute("CREATE TABLE document(id TEXT PRIMARY KEY, course_id TEXT, rel_path TEXT,"
                    + " ext TEXT, role TEXT, pages INTEGER, raw_chars INTEGER, clean_chars INTEGER,"
                    + " low_text_pages INTEGER, skip_reason TEXT, status TEXT, est_tokens INTEGER,"
                    + " sha256 TEXT)");
            st.execute("CREATE TABLE chunk(id TEXT PRIMARY KEY, document_id TEXT, course_id TEXT,"
                    + " seq INTEGER, loc_start INTEGER, loc_end INTEGER, heading_path TEXT, text TEXT,"
                    + " est_tokens INTEGER, summary TEXT, priority TEXT)");
            st.execute("CREATE TABLE task(id TEXT PRIMARY KEY, course_id TEXT, request TEXT,"
                    + " status TEXT, error TEXT, baseline_tokens INTEGER, output_path TEXT,"
                    + " created_at INTEGER, finished_at INTEGER, plan_json TEXT)");
            st.execute("CREATE TABLE section(id TEXT PRIMARY KEY, task_id TEXT, idx INTEGER,"
                    + " chapter TEXT, html TEXT, memory TEXT, input_tokens INTEGER, output_tokens INTEGER)");
            st.execute("CREATE TABLE agent_trace(id INTEGER PRIMARY KEY AUTOINCREMENT, task_id TEXT,"
                    + " agent TEXT, model TEXT, prompt_tokens INTEGER, cache_hit_tokens INTEGER,"
                    + " completion_tokens INTEGER, latency_ms INTEGER, created_at INTEGER)");
            st.execute("INSERT INTO document(id,course_id,rel_path,ext,role,pages,raw_chars,"
                    + " clean_chars,low_text_pages,skip_reason,status,est_tokens,sha256)"
                    + " VALUES('d1','c1','a.ppt','ppt','LECTURE',1,100,90,0,'','OK',63,'sha')");
            st.execute("INSERT INTO chunk(id,document_id,course_id,seq,loc_start,loc_end,"
                    + "heading_path,text,est_tokens,summary,priority)"
                    + " VALUES('k1','d1','c1',0,1,1,'h','t',10,'s','必会')");
        }
    }

    private static int userVersion(Connection conn) throws Exception {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("PRAGMA user_version")) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private static boolean hasColumn(Connection conn, String table, String column) throws Exception {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                if (column.equals(rs.getString("name"))) {
                    return true;
                }
            }
            return false;
        }
    }

    private static boolean tableExists(Connection conn, String table) throws Exception {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT name FROM sqlite_master WHERE type='table' AND name='" + table + "'")) {
            return rs.next();
        }
    }

    private static String queryString(Connection conn, String sql) throws Exception {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }
}