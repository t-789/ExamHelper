package com.examhelper.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.config.ExamHelperProperties;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** v1→v5 / v4→v5 迁移：旧库可升级、新表新列齐全、约束生效、重复执行幂等。 */
class SchemaMigrationTest {

    @TempDir
    Path dir;

    @Test
    void migratesV1ToV5AndBackfillsLocKind() throws Exception {
        Path dbFile = dir.resolve("examhelper.db");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
            createV1(conn);
            SchemaMigrator.migrate(conn, dbFile);

            assertEquals(6, userVersion(conn), "迁移后版本应为 5");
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

            assertV5Structure(conn);
            assertV6Structure(conn);

            SchemaMigrator.migrate(conn, dbFile);
            assertEquals(6, userVersion(conn), "重复迁移应幂等");
        }
        assertTrue(Files.exists(dir.resolve("examhelper.db.bak.0")), "迁移前应备份 v1 库");
    }

    @Test
    void migratesRealV4ToV5WithoutFabricatingHistory() throws Exception {
        Path dbFile = dir.resolve("examhelper.db");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
            createV4(conn);
            exec(conn, "INSERT INTO section(id,task_id,idx,chapter,html,memory,input_tokens,output_tokens)"
                    + " VALUES('s-legacy','t1',0,'第一章','<p>旧内容</p>','旧记忆',10,5)");
            exec(conn, "INSERT INTO review_finding(id,task_id,chapter,rule,severity,slot,message,"
                    + "resolved,created_at,source) VALUES('rf-legacy','t1','第一章','R1','FATAL',"
                    + "'S1','旧质检',0,1000,'RULE')");
            exec(conn, "INSERT INTO baseline(course_id,basis,tokens,coef,method,updated_at)"
                    + " VALUES('c-legacy','CLEAN',1000,1.2,'OLD',1000)");
            exec(conn, "INSERT INTO user_daily_usage(user_id,usage_date,prompt_tokens,"
                    + "cache_hit_tokens,completion_tokens,used_tokens,estimated_tokens,calls,updated_at)"
                    + " VALUES('u-legacy','2026-11-17',10,4,5,15,0,1,1000)");
            SchemaMigrator.migrate(conn, dbFile);

            assertEquals(6, userVersion(conn));
            assertV5Structure(conn);
            assertV6Structure(conn);

            assertEquals(1, count(conn, "SELECT COUNT(*) FROM task"), "历史任务行数不变");
            assertEquals("PARTIAL", queryString(conn, "SELECT status FROM task WHERE id='t1'"));
            assertEquals("USER_STOPPED",
                    queryString(conn, "SELECT stop_reason FROM task WHERE id='t1'"));
            assertEquals(1, count(conn, "SELECT cancel_requested FROM task WHERE id='t1'"));
            assertEquals(2, count(conn, "SELECT COUNT(*) FROM document"), "历史文档行数不变");
            assertEquals("ERROR", queryString(conn, "SELECT status FROM document WHERE id='d-err'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM agent_trace"), "历史 trace 行数不变");
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM import_job"), "历史导入行数不变");
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM section"), "历史章节行数不变");
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM review_finding"), "历史质检行数不变");
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM baseline"), "历史基线行数不变");
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM user_daily_usage"), "历史日用量行数不变");
            assertEquals(15, count(conn, "SELECT used_tokens FROM user_daily_usage "
                    + "WHERE user_id='u-legacy' AND usage_date='2026-11-17'"));
            assertNull(queryString(conn, "SELECT error_code FROM task WHERE id='t1'"),
                    "历史任务没有结构化错误码");

            assertEquals(0, count(conn, "SELECT COUNT(*) FROM index_job"),
                    "不得为历史课程伪造 index_job");
            assertEquals(0, count(conn, "SELECT COUNT(*) FROM index_run"),
                    "不得为历史课程伪造 index_run");
            assertNull(queryString(conn, "SELECT index_run_id FROM agent_trace WHERE id=1"),
                    "历史 trace 的 index_run_id 应为空");
            assertNull(queryString(conn, "SELECT retry_source_key FROM document WHERE id='d-err'"),
                    "历史 ERROR 文档没有来源键");
            assertNull(queryString(conn, "SELECT import_job_id FROM document WHERE id='d-ok'"),
                    "历史文档导入来源为空");
            assertNull(queryString(conn, "SELECT upload_session_id FROM import_job WHERE id='ij-1'"),
                    "历史导入任务没有上传会话");
            assertNull(queryString(conn, "SELECT cancel_requested_at FROM task WHERE id='t1'"),
                    "历史任务停止时间为空");
            assertEquals(0, count(conn, "SELECT retry_count FROM document WHERE id='d-err'"),
                    "历史文档重试次数默认 0");

            SchemaMigrator.migrate(conn, dbFile);
            assertEquals(6, userVersion(conn), "重复迁移应幂等");
        }
        assertTrue(Files.exists(dir.resolve("examhelper.db.bak.4")),
                "v4 库迁移前应备份为 examhelper.db.bak.4");
    }

    @Test
    void enforcesIndexJobConstraintsAndDefaults() throws Exception {
        try (Connection conn = migratedDb("constraints.db")) {
            insertJob(conn, "j1", "c1", 1, "RUNNING", "CHUNK_INDEX", 10, 3,
                    null, 0);
            assertThrows(SQLException.class, () -> insertJob(conn, "j2", "c1", 1, "RUNNING",
                    "CHUNK_INDEX", 10, 0, null, 0), "同一课程只允许一个当前 job");

            insertJob(conn, "j3", "c1", 0, "DONE", "DONE", 10, 10, null, 1);
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM index_job WHERE is_current=1"),
                    "非当前 job 可保留多条");

            assertThrows(SQLException.class, () -> insertJob(conn, "j4", "c2", 1, "RUNNING",
                    "CHUNK_INDEX", 5, 6, null, 0), "processed_chunks 不得超过 total_chunks");
            assertThrows(SQLException.class, () -> insertJob(conn, "j5", "c3", 1, "PARTIAL",
                    "STOPPED", 5, 2, null, 0), "PARTIAL 必须有停止原因");
            insertJob(conn, "j6", "c4", 1, "PARTIAL",
                    "STOPPED", 5, 2, "UNKNOWN", 0);
            assertEquals("UNKNOWN", queryString(conn,
                    "SELECT stop_reason FROM index_job WHERE job_id='j6'"),
                    "数据库只保留历史原因的结构约束，新写值域由 Java 枚举限制");
            assertThrows(SQLException.class, () -> insertJob(conn, "j7", "c5", 1, "DONE",
                    "DONE", 5, 5, null, 0), "DONE 必须 map_complete=1");

            insertJob(conn, "j8", "c6", 1, "PARTIAL", "STOPPED", 5, 2, "USER_STOPPED", 0);
            assertEquals("USER_STOPPED",
                    queryString(conn, "SELECT stop_reason FROM index_job WHERE job_id='j8'"));
        }
    }

    @Test
    void enforcesIndexRunUniquenessAndStopRules() throws Exception {
        try (Connection conn = migratedDb("runs.db")) {
            insertRun(conn, "r1", "j1", 1, "RUNNING", null);
            assertThrows(SQLException.class, () -> insertRun(conn, "r2", "j1", 2, "RUNNING", null),
                    "同一 job 至多一条 RUNNING run");
            assertThrows(SQLException.class, () -> insertRun(conn, "r3", "j1", 1, "DONE", null),
                    "同一 job 的 run_seq 必须唯一");
            assertThrows(SQLException.class, () -> insertRun(conn, "r4", "j1", 3, "PARTIAL", null),
                    "PARTIAL run 必须有停止原因");
            insertRun(conn, "r5", "j1", 3, "PARTIAL", "QUOTA_EXHAUSTED");
            insertRun(conn, "r6", "j1", 4, "DONE", null);
            assertEquals(3, count(conn, "SELECT COUNT(*) FROM index_run WHERE job_id='j1'"));
        }
    }

    @Test
    void enforcesUploadSessionChunkAndRetryUniqueness() throws Exception {
        try (Connection conn = migratedDb("upload.db")) {
            insertSession(conn, "u1", "c1", "owner1", "token1", 2, 0);
            assertEquals(0, count(conn, "SELECT received_chunks FROM upload_session WHERE upload_id='u1'"),
                    "received_chunks 默认应为 0");
            assertThrows(SQLException.class,
                    () -> insertSession(conn, "u2", "c1", "owner1", "token1", 2, 0),
                    "(courseId,ownerId,clientToken) 必须唯一");
            assertThrows(SQLException.class,
                    () -> insertSession(conn, "u3", "c1", "owner1", "token3", 2, 3),
                    "received_chunks 不得超过 total_chunks");

            exec(conn, "INSERT INTO upload_chunk(upload_id,chunk_index,size,sha256,storage_key,"
                    + "confirmed_at) VALUES('u1',0,10,'abc','k0',1)");
            assertThrows(SQLException.class, () -> exec(conn,
                    "INSERT INTO upload_chunk(upload_id,chunk_index,size,sha256,storage_key,"
                            + "confirmed_at) VALUES('u1',0,10,'abc','k0',1)"),
                    "(upload_id,chunk_index) 必须唯一");
            assertThrows(SQLException.class, () -> exec(conn,
                    "INSERT INTO upload_chunk(upload_id,chunk_index,size,sha256,storage_key,"
                            + "confirmed_at) VALUES('u1',-1,10,'abc','k-1',1)"),
                    "chunk_index 不得为负");

            exec(conn, "INSERT INTO document_retry(retry_id,document_id,request_key,status,created_at)"
                    + " VALUES('dr1','d1','req-1','RETRYING',1)");
            assertThrows(SQLException.class, () -> exec(conn,
                    "INSERT INTO document_retry(retry_id,document_id,request_key,status,created_at)"
                            + " VALUES('dr2','d1','req-1','OK',2)"),
                    "(document_id,request_key) 必须唯一");
        }
    }

    @Test
    void importJobUploadSessionIdIsUniqueButNullable() throws Exception {
        try (Connection conn = migratedDb("import.db")) {
            exec(conn, "INSERT INTO import_job(id,course_id,phase,status,upload_session_id)"
                    + " VALUES('i1','c1','DONE','DONE','u1')");
            assertThrows(SQLException.class, () -> exec(conn,
                    "INSERT INTO import_job(id,course_id,phase,status,upload_session_id)"
                            + " VALUES('i2','c1','DONE','DONE','u1')"),
                    "一个上传会话最多关联一个导入任务");
            exec(conn, "INSERT INTO import_job(id,course_id,phase,status,upload_session_id)"
                    + " VALUES('i3','c1','DONE','DONE',NULL)");
            exec(conn, "INSERT INTO import_job(id,course_id,phase,status,upload_session_id)"
                    + " VALUES('i4','c1','DONE','DONE',NULL)");
            assertNull(queryString(conn, "SELECT upload_session_id FROM import_job WHERE id='i3'"),
                    "旧整包/目录导入的 upload_session_id 保持为空");
        }
    }

    @Test
    void enforcesV6RelationshipsAndCascades() throws Exception {
        try (Connection conn = migratedDb("v6-relations.db")) {
            insertV6Rows(conn);

            assertThrows(SQLException.class, () -> exec(conn,
                    "INSERT INTO question_family(family_id,course_id,exact_key,created_at)"
                            + " VALUES('f-dup','c1','exact-1',1)"),
                    "同一课程 exactKey 必须唯一");
            assertThrows(SQLException.class, () -> exec(conn,
                    "INSERT INTO question_unit(unit_id,family_id,course_id,document_id,source_role,"
                            + "ordinal,stem,full_text,source_revision,status,created_at)"
                            + " VALUES('u-blank','f1','c1','d1','EXAM',1,' ','x',1,'ACTIVE',1)"),
                    "空白题干不得入库");

            exec(conn, "INSERT INTO question_family(family_id,course_id,exact_key,created_at)"
                    + " VALUES('f2','c1','exact-2',1)");
            exec(conn, "INSERT INTO question_unit(unit_id,family_id,course_id,document_id,source_role,"
                    + "ordinal,stem,full_text,source_revision,status,created_at)"
                    + " VALUES('u2','f2','c1','d1','HOMEWORK',0,'第二题','第二题原文',1,'ACTIVE',1)");
            exec(conn, "INSERT INTO question_unit_chunk(unit_id,part_ordinal,chunk_id,loc_kind,"
                    + "loc_start,loc_end) VALUES('u2',0,'k1','PAGE',1,1)");
            exec(conn, "INSERT INTO chunk(id,document_id,course_id,seq,loc_kind) "
                    + "VALUES('k2','d1','c1',1,'PAGE')");
            exec(conn, "INSERT INTO question_unit_chunk(unit_id,part_ordinal,chunk_id,loc_kind,"
                    + "loc_start,loc_end) VALUES('u1',1,'k2','PAGE',2,2)");

            assertEquals(2, count(conn, "SELECT COUNT(*) FROM question_unit_chunk WHERE chunk_id='k1'"),
                    "同一片可以承载多个题目单元");
            assertEquals(2, count(conn, "SELECT COUNT(*) FROM question_unit_chunk WHERE unit_id='u1'"),
                    "同一题可以由多个连续片组成");

            exec(conn, "DELETE FROM task WHERE id='t1'");
            assertEquals(0, count(conn, "SELECT COUNT(*) FROM chapter_practice_plan"));
            assertEquals(0, count(conn, "SELECT COUNT(*) FROM chapter_generation_state"));
            assertEquals(0, count(conn, "SELECT COUNT(*) FROM task_practice_citation"));
            assertEquals(0, count(conn, "SELECT COUNT(*) FROM task_practice"));
            assertEquals(0, count(conn, "SELECT COUNT(*) FROM task_question_usage"));

            exec(conn, "DELETE FROM question_family WHERE course_id='c1'");
            assertEquals(0, count(conn, "SELECT COUNT(*) FROM question_unit"));
            assertEquals(0, count(conn, "SELECT COUNT(*) FROM question_unit_chunk"));
            assertEquals(0, count(conn, "SELECT COUNT(*) FROM pragma_foreign_key_check"));
        }
    }

    @Test
    void preservesIndexHistoryWhenRebuildingStopConstraints() throws Exception {
        Path dbFile = dir.resolve("v5-history.db");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
            createV4(conn);
            SchemaMigrator.migrate(conn, dbFile);
            insertJob(conn, "j-legacy", "c-legacy", 1, "PARTIAL", "STOPPED", 5, 2,
                    "BUDGET_EXHAUSTED", 0);
            insertRun(conn, "r-legacy", "j-legacy", 1, "PARTIAL", "BUDGET_EXHAUSTED");
            exec(conn, "PRAGMA user_version=5");

            SchemaMigrator.migrate(conn, dbFile);

            assertEquals(6, userVersion(conn));
            assertEquals("BUDGET_EXHAUSTED", queryString(conn,
                    "SELECT stop_reason FROM index_job WHERE job_id='j-legacy'"));
            assertEquals("BUDGET_EXHAUSTED", queryString(conn,
                    "SELECT stop_reason FROM index_run WHERE run_id='r-legacy'"));
            insertJob(conn, "j-server", "c-server", 1, "PARTIAL", "STOPPED", 5, 2,
                    "SERVER_QUOTA_EXHAUSTED", 0);
            insertRun(conn, "r-server", "j-server", 1, "PARTIAL", "SERVER_QUOTA_EXHAUSTED");
            assertEquals(2, count(conn, "SELECT COUNT(*) FROM index_job"));
            assertEquals(2, count(conn, "SELECT COUNT(*) FROM index_run"));
            assertFalse(tableExists(conn, "index_job_v6"));
            assertFalse(tableExists(conn, "index_run_v6"));
        }
        assertTrue(Files.exists(dir.resolve("v5-history.db.bak.5")));
    }

    @Test
    void rollsBackFailedV6Migration() throws Exception {
        Path dbFile = dir.resolve("v6-rollback.db");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
            createV4(conn);
            SchemaMigrator.migrate(conn, dbFile);
            exec(conn, "PRAGMA user_version=5");
            exec(conn, "DROP TABLE question_unit_chunk");
            exec(conn, "DROP TABLE question_unit");
            exec(conn, "CREATE TABLE question_unit(unit_id TEXT PRIMARY KEY)");
            exec(conn, "DROP TABLE server_daily_usage");

            assertThrows(SQLException.class, () -> SchemaMigrator.migrate(conn, dbFile));

            assertEquals(5, userVersion(conn), "失败迁移不得推进版本");
            assertFalse(tableExists(conn, "index_job_v6"));
            assertFalse(tableExists(conn, "index_run_v6"));
            assertFalse(tableExists(conn, "server_daily_usage"),
                    "失败前不存在的新表不得因半迁移残留");
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM task"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM agent_trace"));
        }
    }

    @Test
    void deletesCourseWithV6RowsWithoutOrphans() throws Exception {
        Path dbFile = dir.resolve("examhelper.db");
        ExamHelperProperties props = new ExamHelperProperties(dir.toString(), "", null, null,
                null, null, null, null, null, null, null, null);
        Db db = new Db(props);
        db.init();
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
            exec(conn, "PRAGMA foreign_keys=ON");
            insertV6Rows(conn);
            exec(conn, "UPDATE task SET status='DONE'");
        }

        db.deleteCourse("c1");

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
            for (String table : new String[]{"question_family", "question_unit", "question_unit_chunk",
                    "exam_blueprint_fragment", "chapter_practice_plan", "chapter_generation_state",
                    "task_practice", "task_practice_citation", "task_question_usage",
                    "course_index_state", "course_index_change", "course", "document", "chunk", "task"}) {
                assertEquals(0, count(conn, "SELECT COUNT(*) FROM " + table), table + " 不应有课程孤儿");
            }
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM server_daily_usage"),
                    "服务器全局用量不属于课程，删除课程不得清除");
            assertEquals(0, count(conn, "SELECT COUNT(*) FROM pragma_foreign_key_check"));
        }
    }

    private static void insertV6Rows(Connection conn) throws Exception {
        exec(conn, "INSERT OR IGNORE INTO course(id,name,type,created_at) VALUES('c1','课程','HARD',1)");
        exec(conn, "INSERT OR IGNORE INTO document(id,course_id,rel_path,role,status) "
                + "VALUES('d1','c1','exam.pdf','EXAM','OK')");
        exec(conn, "INSERT OR IGNORE INTO chunk(id,document_id,course_id,seq,loc_kind,text) "
                + "VALUES('k1','d1','c1',0,'PAGE','第一题 题干')");
        exec(conn, "INSERT OR IGNORE INTO task(id,course_id,request,status,created_at) "
                + "VALUES('t1','c1','整理并配题','RUNNING',1)");
        exec(conn, "INSERT INTO question_family(family_id,course_id,exact_key,near_fingerprint,"
                + "representative_unit_id,created_at) VALUES('f1','c1','exact-1','near-1','u1',1)");
        exec(conn, "INSERT INTO question_unit(unit_id,family_id,course_id,document_id,source_role,"
                + "ordinal,stem,full_text,chapter_numbers_json,source_revision,status,created_at)"
                + " VALUES('u1','f1','c1','d1','EXAM',0,'第一题','第一题 题干','[1]',1,'ACTIVE',1)");
        exec(conn, "INSERT INTO question_unit_chunk(unit_id,part_ordinal,chunk_id,char_start,char_end,"
                + "loc_kind,loc_start,loc_end) VALUES('u1',0,'k1',0,4,'PAGE',1,1)");
        exec(conn, "INSERT INTO exam_blueprint_fragment(course_id,document_id,revision,items_json,"
                + "created_at) VALUES('c1','d1',1,'[]',1)");
        exec(conn, "INSERT INTO chapter_practice_plan(task_id,chapter_key,chapter_index,mode,"
                + "target_count,minimum_count,allows_bank_lookup,plan_json)"
                + " VALUES('t1','ch1',0,'EXACT',1,1,1,'{}')");
        exec(conn, "INSERT INTO chapter_generation_state(task_id,chapter_key,status,updated_at)"
                + " VALUES('t1','ch1','RUNNING',1)");
        exec(conn, "INSERT INTO task_practice(practice_id,task_id,chapter_key,chapter_index,"
                + "practice_index,stem,answer,analysis,source_kind,bank_category,processing,"
                + "answer_origin,family_id,created_at) VALUES('p1','t1','ch1',0,0,'第一题','答案',"
                + "'解析','BANK','EXAM','ORIGINAL','SOURCE','f1',1)");
        exec(conn, "INSERT INTO task_practice_citation(practice_id,slot_kind,slot,target_id)"
                + " VALUES('p1','P','P1','u1')");
        exec(conn, "INSERT INTO task_question_usage(task_id,family_id,first_chapter_key,"
                + "first_chapter_index,first_practice_id,first_used_at,last_used_at)"
                + " VALUES('t1','f1','ch1',0,'p1',1,1)");
        exec(conn, "INSERT INTO course_index_state(course_id,current_revision,current_map_version,"
                + "current_blueprint_revision,updated_at) VALUES('c1',1,1,1,1)");
        exec(conn, "INSERT INTO course_index_change(change_id,course_id,document_id,from_role,to_role,"
                + "revision,status,created_at) VALUES('change1','c1','d1','LECTURE','EXAM',1,"
                + "'PENDING',1)");
        exec(conn, "INSERT INTO server_daily_usage(usage_date,prompt_tokens,cache_hit_tokens,"
                + "completion_tokens,used_tokens,calls,updated_at) VALUES('2026-11-17',10,4,5,15,1,1)");
    }

    private static void assertV5Structure(Connection conn) throws Exception {
        assertTrue(tableExists(conn, "index_job"));
        assertTrue(tableExists(conn, "index_run"));
        assertTrue(tableExists(conn, "upload_session"));
        assertTrue(tableExists(conn, "upload_chunk"));
        assertTrue(tableExists(conn, "document_retry"));

        assertTrue(hasColumn(conn, "agent_trace", "index_run_id"));
        assertTrue(hasColumn(conn, "task", "cancel_requested_at"));
        assertTrue(hasColumn(conn, "task", "pending_stop_reason"));
        assertTrue(hasColumn(conn, "task", "pending_stop_at"));
        assertTrue(hasColumn(conn, "import_job", "upload_session_id"));
        assertTrue(hasColumn(conn, "document", "import_job_id"));
        assertTrue(hasColumn(conn, "document", "retry_source_key"));
        assertTrue(hasColumn(conn, "document", "retry_count"));

        assertTrue(indexExists(conn, "ux_index_job_current"));
        assertTrue(indexExists(conn, "ux_index_run_running"));
        assertTrue(indexExists(conn, "ux_import_job_upload_session"));
    }

    private static void assertV6Structure(Connection conn) throws Exception {
        for (String table : new String[]{"question_family", "question_unit", "question_unit_chunk",
                "exam_blueprint_fragment", "chapter_practice_plan", "chapter_generation_state",
                "task_practice", "task_practice_citation", "task_question_usage",
                "course_index_state", "course_index_change", "server_daily_usage"}) {
            assertTrue(tableExists(conn, table), "缺少 v6 表: " + table);
        }
        assertTrue(hasColumn(conn, "task", "error_code"));
        assertTrue(indexExists(conn, "idx_question_unit_course_revision"));
        assertTrue(indexExists(conn, "idx_question_unit_family"));
        assertTrue(indexExists(conn, "idx_question_unit_chunk_chunk"));
        assertTrue(indexExists(conn, "idx_task_practice_task"));
        assertTrue(indexExists(conn, "idx_task_practice_family"));
        assertTrue(indexExists(conn, "idx_course_index_change_course"));
        assertTrue(indexExists(conn, "idx_trace_created_user"));
    }

    private Connection migratedDb(String name) throws Exception {
        Path dbFile = dir.resolve(name);
        Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile);
        createV1(conn);
        SchemaMigrator.migrate(conn, dbFile);
        try (Statement st = conn.createStatement()) {
            st.execute("PRAGMA foreign_keys=ON");
        }
        return conn;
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

    /** 完整 v4 结构，用于验证真实 v4 库平滑升级与历史数据不变。 */
    private static void createV4(Connection conn) throws Exception {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE course(id TEXT PRIMARY KEY, name TEXT, type TEXT, created_at INTEGER,"
                    + " user_id TEXT)");
            st.execute("CREATE TABLE document(id TEXT PRIMARY KEY, course_id TEXT, rel_path TEXT,"
                    + " ext TEXT, role TEXT, pages INTEGER, raw_chars INTEGER, clean_chars INTEGER,"
                    + " low_text_pages INTEGER, skip_reason TEXT, status TEXT, est_tokens INTEGER,"
                    + " sha256 TEXT, header_footer_lines INTEGER, duplicate_pages INTEGER)");
            st.execute("CREATE TABLE chunk(id TEXT PRIMARY KEY, document_id TEXT, course_id TEXT,"
                    + " seq INTEGER, loc_start INTEGER, loc_end INTEGER, heading_path TEXT, text TEXT,"
                    + " est_tokens INTEGER, summary TEXT, priority TEXT, loc_kind TEXT)");
            st.execute("CREATE VIRTUAL TABLE chunk_fts USING fts5("
                    + "chunk_id UNINDEXED, course_id UNINDEXED, text, tokenize='trigram')");
            st.execute("CREATE TABLE task(id TEXT PRIMARY KEY, course_id TEXT, request TEXT,"
                    + " status TEXT, error TEXT, baseline_tokens INTEGER, output_path TEXT,"
                    + " created_at INTEGER, finished_at INTEGER, plan_json TEXT, invite_code TEXT,"
                    + " depth TEXT, need_practice INTEGER, scope_json TEXT, tokens_used INTEGER,"
                    + " user_id TEXT, rewrite_count INTEGER, cancel_requested INTEGER, stop_reason TEXT)");
            st.execute("CREATE TABLE section(id TEXT PRIMARY KEY, task_id TEXT, idx INTEGER,"
                    + " chapter TEXT, html TEXT, memory TEXT, input_tokens INTEGER,"
                    + " output_tokens INTEGER, reviewed INTEGER, rewritten INTEGER)");
            st.execute("CREATE TABLE agent_trace(id INTEGER PRIMARY KEY AUTOINCREMENT, task_id TEXT,"
                    + " agent TEXT, model TEXT, prompt_tokens INTEGER, cache_hit_tokens INTEGER,"
                    + " completion_tokens INTEGER, latency_ms INTEGER, created_at INTEGER,"
                    + " chapter TEXT, success INTEGER, error_code TEXT, request_id TEXT, user_id TEXT)");
            st.execute("CREATE TABLE chunk_index(chunk_id TEXT PRIMARY KEY, summary TEXT,"
                    + " knowledge_points TEXT, priority TEXT, source TEXT, indexed_at INTEGER)");
            st.execute("CREATE TABLE knowledge_map(course_id TEXT NOT NULL, version INTEGER NOT NULL,"
                    + " tree_json TEXT, source TEXT, chunk_count INTEGER, est_tokens INTEGER,"
                    + " created_at INTEGER, PRIMARY KEY(course_id, version))");
            st.execute("CREATE TABLE exam_blueprint(course_id TEXT PRIMARY KEY, items_json TEXT,"
                    + " created_at INTEGER)");
            st.execute("CREATE TABLE section_memory(task_id TEXT NOT NULL, chapter TEXT NOT NULL,"
                    + " memory_json TEXT, created_at INTEGER, PRIMARY KEY(task_id, chapter))");
            st.execute("CREATE TABLE review_finding(id TEXT PRIMARY KEY, task_id TEXT NOT NULL,"
                    + " chapter TEXT, rule TEXT, severity TEXT, slot TEXT, message TEXT,"
                    + " resolved INTEGER, created_at INTEGER, source TEXT)");
            st.execute("CREATE TABLE task_event(id INTEGER PRIMARY KEY AUTOINCREMENT, task_id TEXT,"
                    + " phase TEXT, status TEXT, message TEXT, latency_ms INTEGER, created_at INTEGER)");
            st.execute("CREATE TABLE import_job(id TEXT PRIMARY KEY, course_id TEXT NOT NULL,"
                    + " phase TEXT, status TEXT, total INTEGER, done INTEGER, failed INTEGER,"
                    + " started_at INTEGER, finished_at INTEGER, error TEXT)");
            st.execute("CREATE TABLE invite(code TEXT PRIMARY KEY, daily_token_limit INTEGER,"
                    + " used_today INTEGER, date TEXT, created_at INTEGER, bonus_tokens INTEGER,"
                    + " status TEXT, expires_at INTEGER, created_by TEXT, used_by TEXT,"
                    + " used_at INTEGER, code_hash TEXT, batch_id TEXT)");
            st.execute("CREATE TABLE baseline(course_id TEXT NOT NULL, basis TEXT NOT NULL,"
                    + " tokens INTEGER, coef REAL, method TEXT, updated_at INTEGER,"
                    + " PRIMARY KEY(course_id, basis))");
            st.execute("CREATE TABLE feedback(id TEXT PRIMARY KEY, task_id TEXT NOT NULL,"
                    + " rating INTEGER, comment TEXT, created_at INTEGER)");
            st.execute("CREATE TABLE user(id TEXT PRIMARY KEY, username TEXT NOT NULL UNIQUE,"
                    + " display_name TEXT, password_hash TEXT NOT NULL, role TEXT, status TEXT,"
                    + " daily_budget_tokens INTEGER, bonus_tokens INTEGER, invite_code TEXT,"
                    + " created_at INTEGER, last_login_at INTEGER, last_login_ip_hash TEXT,"
                    + " failed_login_count INTEGER, locked_until INTEGER)");
            st.execute("CREATE TABLE session(id_hash TEXT PRIMARY KEY, user_id TEXT NOT NULL,"
                    + " created_at INTEGER, last_seen_at INTEGER, expires_at INTEGER, revoked INTEGER,"
                    + " user_agent_hash TEXT, ip_hash TEXT)");
            st.execute("CREATE TABLE user_daily_usage(user_id TEXT NOT NULL, usage_date TEXT NOT NULL,"
                    + " prompt_tokens INTEGER, cache_hit_tokens INTEGER, completion_tokens INTEGER,"
                    + " used_tokens INTEGER, estimated_tokens INTEGER, calls INTEGER,"
                    + " reset_at INTEGER, updated_at INTEGER, PRIMARY KEY(user_id, usage_date))");
            st.execute("CREATE TABLE admin_audit(id TEXT PRIMARY KEY, admin_user_id TEXT NOT NULL,"
                    + " action TEXT NOT NULL, target_type TEXT, target_id TEXT, detail_json TEXT,"
                    + " ip_hash TEXT, created_at INTEGER)");

            st.execute("INSERT INTO course(id,name,type,created_at,user_id)"
                    + " VALUES('c-legacy','历史课程','HARD',1000,NULL)");
            st.execute("INSERT INTO document(id,course_id,rel_path,ext,role,pages,raw_chars,"
                    + " clean_chars,low_text_pages,skip_reason,status,est_tokens,sha256,"
                    + " header_footer_lines,duplicate_pages)"
                    + " VALUES('d-ok','c-legacy','a.pptx','pptx','LECTURE',10,1000,900,0,'',"
                    + "'OK',630,'sha-ok',2,0)");
            st.execute("INSERT INTO document(id,course_id,rel_path,ext,role,pages,raw_chars,"
                    + " clean_chars,low_text_pages,skip_reason,status,est_tokens,sha256,"
                    + " header_footer_lines,duplicate_pages)"
                    + " VALUES('d-err','c-legacy','b.pptx','pptx','LECTURE',0,0,0,0,'解析失败',"
                    + "'ERROR',0,'sha-err',0,0)");
            st.execute("INSERT INTO chunk(id,document_id,course_id,seq,loc_start,loc_end,"
                    + "heading_path,text,est_tokens,summary,priority,loc_kind)"
                    + " VALUES('k1','d-ok','c-legacy',0,1,1,'a','历史片段',10,'摘要','必会','SLIDE')");
            st.execute("INSERT INTO task(id,course_id,request,status,error,baseline_tokens,"
                    + " output_path,created_at,finished_at,plan_json,invite_code,depth,need_practice,"
                    + " scope_json,tokens_used,user_id,rewrite_count,cancel_requested,stop_reason)"
                    + " VALUES('t1','c-legacy','整理','PARTIAL',NULL,100,NULL,1000,2000,NULL,NULL,"
                    + " 'standard',0,NULL,1234,NULL,0,1,'USER_STOPPED')");
            st.execute("INSERT INTO agent_trace(task_id,agent,model,prompt_tokens,cache_hit_tokens,"
                    + "completion_tokens,latency_ms,created_at,chapter,success,error_code,request_id,"
                    + "user_id) VALUES('course:c-legacy','Indexer','flash',10,5,3,100,1100,NULL,1,"
                    + "NULL,NULL,NULL)");
            st.execute("INSERT INTO import_job(id,course_id,phase,status,total,done,failed,"
                    + "started_at,finished_at,error)"
                    + " VALUES('ij-1','c-legacy','DONE','DONE',2,2,0,900,1000,NULL)");
            st.execute("PRAGMA user_version=4");
        }
    }

    private static void insertJob(Connection conn, String jobId, String courseId, int current,
                                  String status, String phase, int total, int processed,
                                  String stopReason, int mapComplete) throws SQLException {
        exec(conn, "INSERT INTO index_job(job_id,course_id,is_current,status,phase,total_chunks,"
                + "processed_chunks,map_complete,stop_reason,created_at,updated_at)"
                + " VALUES('" + jobId + "','" + courseId + "'," + current + ",'" + status + "','"
                + phase + "'," + total + "," + processed + "," + mapComplete + ","
                + (stopReason == null ? "NULL" : "'" + stopReason + "'") + ",1,1)");
    }

    private static void insertRun(Connection conn, String runId, String jobId, int runSeq,
                                  String status, String stopReason) throws SQLException {
        exec(conn, "INSERT INTO index_run(run_id,job_id,run_seq,status,phase,started_at,stop_reason)"
                + " VALUES('" + runId + "','" + jobId + "'," + runSeq + ",'" + status + "','"
                + ("RUNNING".equals(status) ? "CHUNK_INDEX" : "DONE") + "',1,"
                + (stopReason == null ? "NULL" : "'" + stopReason + "'") + ")");
    }

    private static void insertSession(Connection conn, String uploadId, String courseId,
                                      String ownerId, String clientToken, int totalChunks,
                                      int receivedChunks) throws SQLException {
        exec(conn, "INSERT INTO upload_session(upload_id,course_id,owner_id,client_token,file_name,"
                + "file_size,chunk_size,total_chunks,received_chunks,status,created_at,updated_at,"
                + "expires_at) VALUES('" + uploadId + "','" + courseId + "','" + ownerId + "','"
                + clientToken + "','materials.zip',1024,512," + totalChunks + "," + receivedChunks
                + ",'UPLOADING',1,1,2)");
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

    private static boolean indexExists(Connection conn, String index) throws Exception {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT name FROM sqlite_master WHERE type='index' AND name='" + index + "'")) {
            return rs.next();
        }
    }

    private static String queryString(Connection conn, String sql) throws Exception {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private static int count(Connection conn, String sql) throws Exception {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private static void exec(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }
}
