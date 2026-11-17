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
 * v4 = 任务停止标记与停止原因（用户主动部分完成），
 * v5 = 索引任务/执行、上传会话/分片、单文件重试与停止/来源扩展。
 * 迁移在单事务内完成；失败回滚并拒绝启动，避免半迁移状态。
 */
public final class SchemaMigrator {

    public static final int TARGET_VERSION = 6;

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
            migrateToV5(conn);
            migrateToV6(conn);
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

    /**
     * v5：索引任务与执行历史、上传会话与分片、单文件重试、生成停止候选、导入来源。
     * 只扩展既有表，不为历史课程伪造 index_job/index_run；全部 DDL 幂等。
     */
    private static void migrateToV5(Connection conn) throws SQLException {
        addColumn(conn, "agent_trace", "index_run_id", "TEXT");
        addColumn(conn, "task", "cancel_requested_at", "INTEGER");
        addColumn(conn, "task", "pending_stop_reason", "TEXT");
        addColumn(conn, "task", "pending_stop_at", "INTEGER");
        addColumn(conn, "import_job", "upload_session_id", "TEXT");
        addColumn(conn, "document", "import_job_id", "TEXT");
        addColumn(conn, "document", "retry_source_key", "TEXT");
        addColumn(conn, "document", "retry_count", "INTEGER NOT NULL DEFAULT 0");

        try (Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE IF NOT EXISTS index_job(
                      job_id TEXT PRIMARY KEY,
                      course_id TEXT NOT NULL,
                      owner_id TEXT,
                      is_current INTEGER NOT NULL DEFAULT 1,
                      current_run_id TEXT,
                      status TEXT NOT NULL,
                      phase TEXT NOT NULL,
                      total_chunks INTEGER NOT NULL DEFAULT 0,
                      processed_chunks INTEGER NOT NULL DEFAULT 0,
                      total_files INTEGER NOT NULL DEFAULT 0,
                      processed_files INTEGER NOT NULL DEFAULT 0,
                      failed_files INTEGER NOT NULL DEFAULT 0,
                      current_files_json TEXT,
                      current_file_overflow INTEGER NOT NULL DEFAULT 0,
                      batch_index INTEGER NOT NULL DEFAULT 0,
                      batch_count INTEGER NOT NULL DEFAULT 0,
                      map_version INTEGER NOT NULL DEFAULT 0,
                      map_complete INTEGER NOT NULL DEFAULT 0,
                      mode TEXT,
                      token_budget INTEGER NOT NULL DEFAULT 0,
                      tokens_used INTEGER NOT NULL DEFAULT 0,
                      stop_reason TEXT,
                      last_error TEXT,
                      snapshot_revision INTEGER NOT NULL DEFAULT 0,
                      snapshot_saved_at INTEGER,
                      created_at INTEGER NOT NULL,
                      updated_at INTEGER NOT NULL,
                      finished_at INTEGER,
                      CHECK (total_chunks >= 0 AND processed_chunks >= 0
                             AND processed_chunks <= total_chunks
                             AND total_files >= 0 AND processed_files >= 0
                             AND processed_files <= total_files
                             AND failed_files >= 0 AND failed_files <= total_files),
                      CHECK (status <> 'PARTIAL'
                             OR (stop_reason IS NOT NULL
                                 AND stop_reason IN ('USER_STOPPED','QUOTA_EXHAUSTED','BUDGET_EXHAUSTED'))),
                      CHECK (status = 'PARTIAL' OR stop_reason IS NULL),
                      CHECK (status <> 'DONE' OR map_complete = 1))""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS index_run(
                      run_id TEXT PRIMARY KEY,
                      job_id TEXT NOT NULL,
                      run_seq INTEGER NOT NULL,
                      resumed_from_run_id TEXT,
                      status TEXT NOT NULL,
                      phase TEXT NOT NULL,
                      start_processed INTEGER NOT NULL DEFAULT 0,
                      run_processed INTEGER NOT NULL DEFAULT 0,
                      failed_batches INTEGER NOT NULL DEFAULT 0,
                      prompt_tokens INTEGER NOT NULL DEFAULT 0,
                      completion_tokens INTEGER NOT NULL DEFAULT 0,
                      started_at INTEGER NOT NULL,
                      finished_at INTEGER,
                      stop_requested INTEGER NOT NULL DEFAULT 0,
                      pending_stop_reason TEXT,
                      pending_stop_at INTEGER,
                      stop_reason TEXT,
                      last_error TEXT,
                      UNIQUE(job_id, run_seq),
                      CHECK (start_processed >= 0 AND run_processed >= 0
                             AND failed_batches >= 0
                             AND prompt_tokens >= 0 AND completion_tokens >= 0),
                      CHECK (status <> 'PARTIAL'
                             OR (stop_reason IS NOT NULL
                                 AND stop_reason IN ('USER_STOPPED','QUOTA_EXHAUSTED','BUDGET_EXHAUSTED'))),
                      CHECK (status = 'PARTIAL' OR stop_reason IS NULL))""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS upload_session(
                      upload_id TEXT PRIMARY KEY,
                      course_id TEXT NOT NULL,
                      owner_id TEXT NOT NULL,
                      client_token TEXT NOT NULL,
                      file_name TEXT NOT NULL,
                      file_size INTEGER NOT NULL,
                      last_modified INTEGER,
                      chunk_size INTEGER NOT NULL,
                      total_chunks INTEGER NOT NULL,
                      received_chunks INTEGER NOT NULL DEFAULT 0,
                      status TEXT NOT NULL,
                      archive_sha256 TEXT,
                      import_job_id TEXT,
                      error TEXT,
                      created_at INTEGER NOT NULL,
                      updated_at INTEGER NOT NULL,
                      expires_at INTEGER NOT NULL,
                      completed_at INTEGER,
                      UNIQUE(course_id, owner_id, client_token),
                      CHECK (file_size >= 0 AND total_chunks >= 1 AND chunk_size > 0
                             AND received_chunks >= 0 AND received_chunks <= total_chunks))""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS upload_chunk(
                      upload_id TEXT NOT NULL,
                      chunk_index INTEGER NOT NULL,
                      size INTEGER NOT NULL,
                      sha256 TEXT NOT NULL,
                      storage_key TEXT NOT NULL,
                      confirmed_at INTEGER NOT NULL,
                      PRIMARY KEY(upload_id, chunk_index),
                      CHECK (chunk_index >= 0 AND size >= 0))""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS document_retry(
                      retry_id TEXT PRIMARY KEY,
                      document_id TEXT NOT NULL,
                      request_key TEXT NOT NULL,
                      status TEXT NOT NULL,
                      error TEXT,
                      created_at INTEGER NOT NULL,
                      started_at INTEGER,
                      finished_at INTEGER,
                      UNIQUE(document_id, request_key))""");

            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS ux_index_job_current "
                    + "ON index_job(course_id) WHERE is_current=1");
            st.execute("CREATE INDEX IF NOT EXISTS idx_index_job_course "
                    + "ON index_job(course_id, created_at)");
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS ux_index_run_running "
                    + "ON index_run(job_id) WHERE status='RUNNING'");
            st.execute("CREATE INDEX IF NOT EXISTS idx_index_run_job ON index_run(job_id, run_seq)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_upload_session_active "
                    + "ON upload_session(course_id, owner_id, status)");
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS ux_import_job_upload_session "
                    + "ON import_job(upload_session_id) WHERE upload_session_id IS NOT NULL");
            st.execute("CREATE INDEX IF NOT EXISTS idx_document_import_job ON document(import_job_id)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_document_retry_doc "
                    + "ON document_retry(document_id, created_at)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_trace_run ON agent_trace(index_run_id)");
        }
    }

    private static void migrateToV6(Connection conn) throws SQLException {
        addColumn(conn, "task", "error_code", "TEXT");
        rebuildIndexJobStopConstraint(conn);
        rebuildIndexRunStopConstraint(conn);
        try (Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE IF NOT EXISTS question_family(
                      family_id TEXT PRIMARY KEY,
                      course_id TEXT NOT NULL,
                      exact_key TEXT NOT NULL,
                      near_fingerprint TEXT,
                      representative_unit_id TEXT,
                      created_at INTEGER NOT NULL,
                      UNIQUE(course_id, exact_key),
                      FOREIGN KEY(course_id) REFERENCES course(id) ON DELETE CASCADE)""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS question_unit(
                      unit_id TEXT PRIMARY KEY,
                      family_id TEXT NOT NULL,
                      course_id TEXT NOT NULL,
                      document_id TEXT NOT NULL,
                      source_role TEXT NOT NULL CHECK(source_role IN ('EXAM','HOMEWORK')),
                      ordinal INTEGER NOT NULL CHECK(ordinal >= 0),
                      stem TEXT NOT NULL CHECK(length(trim(stem)) > 0),
                      full_text TEXT NOT NULL,
                      answer_text TEXT,
                      analysis_text TEXT,
                      chapter_numbers_json TEXT NOT NULL DEFAULT '[]',
                      source_revision INTEGER NOT NULL CHECK(source_revision >= 0),
                      status TEXT NOT NULL CHECK(status IN ('ACTIVE','SUPERSEDED')),
                      created_at INTEGER NOT NULL,
                      FOREIGN KEY(family_id) REFERENCES question_family(family_id) ON DELETE CASCADE,
                      FOREIGN KEY(course_id) REFERENCES course(id) ON DELETE CASCADE,
                      FOREIGN KEY(document_id) REFERENCES document(id) ON DELETE CASCADE)""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS question_unit_chunk(
                      unit_id TEXT NOT NULL,
                      part_ordinal INTEGER NOT NULL CHECK(part_ordinal >= 0),
                      chunk_id TEXT NOT NULL,
                      char_start INTEGER CHECK(char_start IS NULL OR char_start >= 0),
                      char_end INTEGER CHECK(char_end IS NULL OR char_end >= char_start),
                      loc_kind TEXT NOT NULL,
                      loc_start INTEGER NOT NULL,
                      loc_end INTEGER NOT NULL,
                      PRIMARY KEY(unit_id, part_ordinal),
                      FOREIGN KEY(unit_id) REFERENCES question_unit(unit_id) ON DELETE CASCADE,
                      FOREIGN KEY(chunk_id) REFERENCES chunk(id) ON DELETE CASCADE)""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS exam_blueprint_fragment(
                      course_id TEXT NOT NULL,
                      document_id TEXT NOT NULL,
                      revision INTEGER NOT NULL CHECK(revision >= 0),
                      items_json TEXT NOT NULL,
                      created_at INTEGER NOT NULL,
                      PRIMARY KEY(course_id, document_id, revision),
                      FOREIGN KEY(course_id) REFERENCES course(id) ON DELETE CASCADE,
                      FOREIGN KEY(document_id) REFERENCES document(id) ON DELETE CASCADE)""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS chapter_practice_plan(
                      task_id TEXT NOT NULL,
                      chapter_key TEXT NOT NULL,
                      chapter_index INTEGER NOT NULL CHECK(chapter_index >= 0),
                      mode TEXT NOT NULL CHECK(mode IN ('NONE','EXACT','AT_LEAST','AT_MOST')),
                      target_count INTEGER CHECK(target_count IS NULL OR target_count >= 0),
                      minimum_count INTEGER NOT NULL DEFAULT 0 CHECK(minimum_count >= 0),
                      user_maximum INTEGER CHECK(user_maximum IS NULL OR user_maximum >= 0),
                      allows_bank_lookup INTEGER NOT NULL DEFAULT 1
                        CHECK(allows_bank_lookup IN (0,1)),
                      plan_json TEXT NOT NULL,
                      PRIMARY KEY(task_id, chapter_key),
                      UNIQUE(task_id, chapter_index),
                      FOREIGN KEY(task_id) REFERENCES task(id) ON DELETE CASCADE)""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS chapter_generation_state(
                      task_id TEXT NOT NULL,
                      chapter_key TEXT NOT NULL,
                      rewrite_used INTEGER NOT NULL DEFAULT 0 CHECK(rewrite_used IN (0,1)),
                      status TEXT NOT NULL,
                      fatal_count INTEGER NOT NULL DEFAULT 0 CHECK(fatal_count >= 0),
                      retrieval_status TEXT CHECK(retrieval_status IS NULL
                        OR retrieval_status IN ('EMPTY','OK','FAILED')),
                      retrieval_latency_ms INTEGER NOT NULL DEFAULT 0
                        CHECK(retrieval_latency_ms >= 0),
                      updated_at INTEGER NOT NULL,
                      PRIMARY KEY(task_id, chapter_key),
                      FOREIGN KEY(task_id) REFERENCES task(id) ON DELETE CASCADE)""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS task_practice(
                      practice_id TEXT PRIMARY KEY,
                      task_id TEXT NOT NULL,
                      section_id TEXT,
                      chapter_key TEXT NOT NULL,
                      chapter_index INTEGER NOT NULL CHECK(chapter_index >= 0),
                      practice_index INTEGER NOT NULL CHECK(practice_index >= 0),
                      stem TEXT NOT NULL CHECK(length(trim(stem)) > 0),
                      answer TEXT NOT NULL CHECK(length(trim(answer)) > 0),
                      analysis TEXT NOT NULL CHECK(length(trim(analysis)) > 0),
                      identity_text TEXT,
                      source_kind TEXT NOT NULL CHECK(source_kind IN ('BANK','SELF')),
                      bank_category TEXT CHECK(bank_category IS NULL
                        OR bank_category IN ('EXAM','HOMEWORK')),
                      processing TEXT CHECK(processing IS NULL
                        OR processing IN ('ORIGINAL','ADAPTED')),
                      answer_origin TEXT NOT NULL CHECK(answer_origin IN ('SOURCE','MODEL_DERIVED')),
                      family_id TEXT,
                      reused_from_practice_id TEXT,
                      cross_chapter_reuse INTEGER NOT NULL DEFAULT 0
                        CHECK(cross_chapter_reuse IN (0,1)),
                      created_at INTEGER NOT NULL,
                      UNIQUE(task_id, chapter_key, practice_index),
                      FOREIGN KEY(task_id) REFERENCES task(id) ON DELETE CASCADE)""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS task_practice_citation(
                      practice_id TEXT NOT NULL,
                      slot_kind TEXT NOT NULL CHECK(slot_kind IN ('S','P')),
                      slot TEXT NOT NULL,
                      target_id TEXT NOT NULL,
                      PRIMARY KEY(practice_id, slot_kind, slot),
                      FOREIGN KEY(practice_id) REFERENCES task_practice(practice_id) ON DELETE CASCADE)""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS task_question_usage(
                      task_id TEXT NOT NULL,
                      family_id TEXT NOT NULL,
                      first_chapter_key TEXT NOT NULL,
                      first_chapter_index INTEGER NOT NULL CHECK(first_chapter_index >= 0),
                      first_practice_id TEXT NOT NULL,
                      use_count INTEGER NOT NULL DEFAULT 1 CHECK(use_count >= 1),
                      first_used_at INTEGER NOT NULL,
                      last_used_at INTEGER NOT NULL,
                      PRIMARY KEY(task_id, family_id),
                      FOREIGN KEY(task_id) REFERENCES task(id) ON DELETE CASCADE)""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS course_index_state(
                      course_id TEXT PRIMARY KEY,
                      current_revision INTEGER NOT NULL DEFAULT 0 CHECK(current_revision >= 0),
                      consistency_status TEXT NOT NULL DEFAULT 'CURRENT'
                        CHECK(consistency_status IN ('CURRENT','REBUILD_REQUIRED','REBUILDING')),
                      current_map_version INTEGER NOT NULL DEFAULT 0 CHECK(current_map_version >= 0),
                      current_blueprint_revision INTEGER NOT NULL DEFAULT 0
                        CHECK(current_blueprint_revision >= 0),
                      updated_at INTEGER NOT NULL,
                      FOREIGN KEY(course_id) REFERENCES course(id) ON DELETE CASCADE)""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS course_index_change(
                      change_id TEXT PRIMARY KEY,
                      course_id TEXT NOT NULL,
                      document_id TEXT NOT NULL,
                      from_role TEXT NOT NULL,
                      to_role TEXT NOT NULL,
                      revision INTEGER NOT NULL CHECK(revision >= 0),
                      status TEXT NOT NULL,
                      created_at INTEGER NOT NULL,
                      UNIQUE(course_id, document_id, revision),
                      FOREIGN KEY(course_id) REFERENCES course(id) ON DELETE CASCADE,
                      FOREIGN KEY(document_id) REFERENCES document(id) ON DELETE CASCADE)""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS server_daily_usage(
                      usage_date TEXT PRIMARY KEY,
                      prompt_tokens INTEGER NOT NULL DEFAULT 0 CHECK(prompt_tokens >= 0),
                      cache_hit_tokens INTEGER NOT NULL DEFAULT 0 CHECK(cache_hit_tokens >= 0),
                      completion_tokens INTEGER NOT NULL DEFAULT 0 CHECK(completion_tokens >= 0),
                      used_tokens INTEGER NOT NULL DEFAULT 0 CHECK(used_tokens >= 0),
                      calls INTEGER NOT NULL DEFAULT 0 CHECK(calls >= 0),
                      updated_at INTEGER NOT NULL)""");
            st.execute("CREATE INDEX IF NOT EXISTS idx_question_unit_course_revision "
                    + "ON question_unit(course_id, source_revision, status, source_role)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_question_unit_family ON question_unit(family_id)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_question_unit_document "
                    + "ON question_unit(document_id, status, source_revision)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_question_unit_chunk_chunk "
                    + "ON question_unit_chunk(chunk_id, unit_id)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_task_practice_task "
                    + "ON task_practice(task_id, chapter_index)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_task_practice_family ON task_practice(family_id)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_course_index_change_course "
                    + "ON course_index_change(course_id, revision, status)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_trace_created_user "
                    + "ON agent_trace(created_at, user_id)");
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS ux_index_job_current "
                    + "ON index_job(course_id) WHERE is_current=1");
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS ux_index_run_running "
                    + "ON index_run(job_id) WHERE status='RUNNING'");
            st.execute("CREATE INDEX IF NOT EXISTS idx_index_job_course ON index_job(course_id, created_at)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_index_run_job ON index_run(job_id, run_seq)");
        }
    }

    private static void rebuildIndexJobStopConstraint(Connection conn) throws SQLException {

        long before = rowCount(conn, "index_job");
        try (Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE index_job_v6(
                      job_id TEXT PRIMARY KEY,
                      course_id TEXT NOT NULL,
                      owner_id TEXT,
                      is_current INTEGER NOT NULL DEFAULT 1,
                      current_run_id TEXT,
                      status TEXT NOT NULL,
                      phase TEXT NOT NULL,
                      total_chunks INTEGER NOT NULL DEFAULT 0,
                      processed_chunks INTEGER NOT NULL DEFAULT 0,
                      total_files INTEGER NOT NULL DEFAULT 0,
                      processed_files INTEGER NOT NULL DEFAULT 0,
                      failed_files INTEGER NOT NULL DEFAULT 0,
                      current_files_json TEXT,
                      current_file_overflow INTEGER NOT NULL DEFAULT 0,
                      batch_index INTEGER NOT NULL DEFAULT 0,
                      batch_count INTEGER NOT NULL DEFAULT 0,
                      map_version INTEGER NOT NULL DEFAULT 0,
                      map_complete INTEGER NOT NULL DEFAULT 0,
                      mode TEXT,
                      token_budget INTEGER NOT NULL DEFAULT 0,
                      tokens_used INTEGER NOT NULL DEFAULT 0,
                      stop_reason TEXT,
                      last_error TEXT,
                      snapshot_revision INTEGER NOT NULL DEFAULT 0,
                      snapshot_saved_at INTEGER,
                      created_at INTEGER NOT NULL,
                      updated_at INTEGER NOT NULL,
                      finished_at INTEGER,
                      CHECK (total_chunks >= 0 AND processed_chunks >= 0
                             AND processed_chunks <= total_chunks
                             AND total_files >= 0 AND processed_files >= 0
                             AND processed_files <= total_files
                             AND failed_files >= 0 AND failed_files <= total_files),
                      CHECK (status <> 'PARTIAL' OR stop_reason IS NOT NULL),
                      CHECK (status = 'PARTIAL' OR stop_reason IS NULL),
                      CHECK (status <> 'DONE' OR map_complete = 1))""");
            st.execute("INSERT INTO index_job_v6 SELECT * FROM index_job");
            if (rowCount(conn, "index_job_v6") != before) {
                throw new SQLException("index_job v6 复制行数不一致");
            }
            st.execute("DROP TABLE index_job");
            st.execute("ALTER TABLE index_job_v6 RENAME TO index_job");
        }
    }

    private static void rebuildIndexRunStopConstraint(Connection conn) throws SQLException {

        long before = rowCount(conn, "index_run");
        try (Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE index_run_v6(
                      run_id TEXT PRIMARY KEY,
                      job_id TEXT NOT NULL,
                      run_seq INTEGER NOT NULL,
                      resumed_from_run_id TEXT,
                      status TEXT NOT NULL,
                      phase TEXT NOT NULL,
                      start_processed INTEGER NOT NULL DEFAULT 0,
                      run_processed INTEGER NOT NULL DEFAULT 0,
                      failed_batches INTEGER NOT NULL DEFAULT 0,
                      prompt_tokens INTEGER NOT NULL DEFAULT 0,
                      completion_tokens INTEGER NOT NULL DEFAULT 0,
                      started_at INTEGER NOT NULL,
                      finished_at INTEGER,
                      stop_requested INTEGER NOT NULL DEFAULT 0,
                      pending_stop_reason TEXT,
                      pending_stop_at INTEGER,
                      stop_reason TEXT,
                      last_error TEXT,
                      UNIQUE(job_id, run_seq),
                      CHECK (start_processed >= 0 AND run_processed >= 0
                             AND failed_batches >= 0
                             AND prompt_tokens >= 0 AND completion_tokens >= 0),
                      CHECK (status <> 'PARTIAL' OR stop_reason IS NOT NULL),
                      CHECK (status = 'PARTIAL' OR stop_reason IS NULL))""");
            st.execute("INSERT INTO index_run_v6 SELECT * FROM index_run");
            if (rowCount(conn, "index_run_v6") != before) {
                throw new SQLException("index_run v6 复制行数不一致");
            }
            st.execute("DROP TABLE index_run");
            st.execute("ALTER TABLE index_run_v6 RENAME TO index_run");
        }
    }


    private static long rowCount(Connection conn, String table) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            return rs.next() ? rs.getLong(1) : 0;
        }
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