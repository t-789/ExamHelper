package com.examhelper.store;

import com.examhelper.config.ExamHelperProperties;
import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.Course;
import com.examhelper.model.Models.DocumentRetryRow;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.ImportJobRow;
import com.examhelper.model.Models.KnowledgeMapRow;
import com.examhelper.model.Models.SectionRow;
import com.examhelper.model.Models.TaskEventRow;
import com.examhelper.model.Models.TaskRow;
import com.examhelper.model.Models.TokenTotal;
import com.examhelper.model.Models.TraceRow;
import com.examhelper.model.Models.UploadChunkRow;
import com.examhelper.model.Models.UploadSessionRow;
import jakarta.annotation.PostConstruct;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/**
 * SQLite 存储。原型阶段用单连接 + 方法级同步，足够支撑单机演示；
 * FTS5 trigram 用于中文检索，查询词少于 3 字时回退 LIKE。
 * schema 升级由 {@link SchemaMigrator} 负责，失败时拒绝启动。
 *
 * <p>锁粒度约定：所有 synchronized 方法只包含短 SQL 或短事务；
 * LLM HTTP、zip 解压、Office 解析与大文件哈希一律在锁外执行。
 */
@Component
public class Db {

    private final Path dbFile;
    private Connection conn;

    public Db(ExamHelperProperties props) {
        this.dbFile = Path.of(props.dataDir(), "examhelper.db");
    }

    @PostConstruct
    public synchronized void init() {
        try {
            Files.createDirectories(dbFile.getParent());
            conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath());
            try (Statement st = conn.createStatement()) {
                st.execute("PRAGMA journal_mode=WAL");
                st.execute("PRAGMA foreign_keys=ON");
                st.execute("PRAGMA busy_timeout=5000");
                st.execute("""
                        CREATE TABLE IF NOT EXISTS course(
                          id TEXT PRIMARY KEY, name TEXT NOT NULL, type TEXT NOT NULL DEFAULT 'HARD',
                          created_at INTEGER NOT NULL)""");
                st.execute("""
                        CREATE TABLE IF NOT EXISTS document(
                          id TEXT PRIMARY KEY, course_id TEXT NOT NULL, rel_path TEXT NOT NULL,
                          ext TEXT, role TEXT, pages INTEGER DEFAULT 0, raw_chars INTEGER DEFAULT 0,
                          clean_chars INTEGER DEFAULT 0, low_text_pages INTEGER DEFAULT 0,
                          skip_reason TEXT, status TEXT, est_tokens INTEGER DEFAULT 0, sha256 TEXT)""");
                st.execute("""
                        CREATE TABLE IF NOT EXISTS chunk(
                          id TEXT PRIMARY KEY, document_id TEXT NOT NULL, course_id TEXT NOT NULL,
                          seq INTEGER, loc_start INTEGER, loc_end INTEGER, heading_path TEXT,
                          text TEXT, est_tokens INTEGER, summary TEXT, priority TEXT DEFAULT '了解')""");
                st.execute("""
                        CREATE VIRTUAL TABLE IF NOT EXISTS chunk_fts USING fts5(
                          chunk_id UNINDEXED, course_id UNINDEXED, text, tokenize='trigram')""");
                st.execute("""
                        CREATE TABLE IF NOT EXISTS task(
                          id TEXT PRIMARY KEY, course_id TEXT NOT NULL, request TEXT, status TEXT,
                          error TEXT, baseline_tokens INTEGER DEFAULT 0, output_path TEXT,
                          created_at INTEGER, finished_at INTEGER, plan_json TEXT)""");
                st.execute("""
                        CREATE TABLE IF NOT EXISTS section(
                          id TEXT PRIMARY KEY, task_id TEXT NOT NULL, idx INTEGER, chapter TEXT,
                          html TEXT, memory TEXT, input_tokens INTEGER DEFAULT 0,
                          output_tokens INTEGER DEFAULT 0)""");
                st.execute("""
                        CREATE TABLE IF NOT EXISTS agent_trace(
                          id INTEGER PRIMARY KEY AUTOINCREMENT, task_id TEXT, agent TEXT, model TEXT,
                          prompt_tokens INTEGER DEFAULT 0, cache_hit_tokens INTEGER DEFAULT 0,
                          completion_tokens INTEGER DEFAULT 0, latency_ms INTEGER DEFAULT 0,
                          created_at INTEGER)""");
            }
            SchemaMigrator.migrate(conn, dbFile);
        } catch (Exception e) {
            throw new IllegalStateException("初始化 SQLite 失败: " + dbFile, e);
        }
    }

    /** 在单事务中执行一组写操作；失败回滚并抛出运行时异常。 */
    public synchronized <T> T inTransaction(Supplier<T> work) {
        boolean original;
        try {
            original = conn.getAutoCommit();
            conn.setAutoCommit(false);
        } catch (SQLException e) {
            throw new IllegalStateException("开启事务失败", e);
        }
        try {
            T result = work.get();
            conn.commit();
            return result;
        } catch (RuntimeException e) {
            rollbackQuietly();
            throw e;
        } catch (SQLException e) {
            rollbackQuietly();
            throw new IllegalStateException("事务提交失败", e);
        } finally {
            try {
                conn.setAutoCommit(original);
            } catch (SQLException ignored) {
                // 恢复自动提交失败时，后续写操作会显式报错
            }
        }
    }

    public void inTransaction(Runnable work) {
        inTransaction(() -> {
            work.run();
            return null;
        });
    }

    private void rollbackQuietly() {
        try {
            conn.rollback();
        } catch (SQLException ignored) {
            // 保留原始异常
        }
    }

    // ---------------- course ----------------

    public synchronized void insertCourse(Course c) {
        insertCourse(c, null);
    }

    public synchronized void insertCourse(Course c, String userId) {
        update("INSERT INTO course(id,name,type,created_at,user_id) VALUES(?,?,?,?,?)",
                c.id(), c.name(), c.type(), c.createdAt(), userId);
    }

    public synchronized List<Course> listCourses() {
        return query("SELECT * FROM course ORDER BY created_at DESC", rs -> new Course(
                rs.getString("id"), rs.getString("name"), rs.getString("type"),
                rs.getLong("created_at")));
    }

    public synchronized List<Course> listCoursesByOwner(String userId) {
        return query("SELECT * FROM course WHERE user_id=? ORDER BY created_at DESC",
                rs -> new Course(rs.getString("id"), rs.getString("name"),
                        rs.getString("type"), rs.getLong("created_at")), userId);
    }

    /** 存量课程的 user_id 为空，视为 legacy，仅管理员可见。 */
    public synchronized String getCourseOwner(String id) {
        List<String> list = query("SELECT user_id FROM course WHERE id=?",
                rs -> rs.getString(1), id);
        return list.isEmpty() ? null : list.get(0);
    }

    public synchronized Course getCourse(String id) {
        List<Course> list = query("SELECT * FROM course WHERE id=?", rs -> new Course(
                rs.getString("id"), rs.getString("name"), rs.getString("type"),
                rs.getLong("created_at")), id);
        return list.isEmpty() ? null : list.get(0);
    }

    public synchronized void deleteCourse(String id) {
        inTransaction(() -> {
            if (listTasks(id).stream().anyMatch(t -> !terminalTask(t.status()))) {
                throw com.examhelper.web.ApiException.conflict("COURSE_BUSY", "课程仍有生成任务，请先停止任务并等待结束后再删除");
            }
            update("DELETE FROM task_practice_citation WHERE practice_id IN "
                    + "(SELECT practice_id FROM task_practice WHERE task_id IN "
                    + "(SELECT id FROM task WHERE course_id=?))", id);
            update("DELETE FROM task_question_usage WHERE task_id IN "
                    + "(SELECT id FROM task WHERE course_id=?)", id);
            update("DELETE FROM task_practice WHERE task_id IN (SELECT id FROM task WHERE course_id=?)", id);
            update("DELETE FROM chapter_generation_state WHERE task_id IN "
                    + "(SELECT id FROM task WHERE course_id=?)", id);
            update("DELETE FROM chapter_practice_plan WHERE task_id IN "
                    + "(SELECT id FROM task WHERE course_id=?)", id);
            update("DELETE FROM question_unit_chunk WHERE unit_id IN "
                    + "(SELECT unit_id FROM question_unit WHERE course_id=?)", id);
            update("DELETE FROM question_unit WHERE course_id=?", id);
            update("DELETE FROM question_family WHERE course_id=?", id);
            update("DELETE FROM course_index_change WHERE course_id=?", id);
            update("DELETE FROM course_index_state WHERE course_id=?", id);
            update("DELETE FROM exam_blueprint_fragment WHERE course_id=?", id);
            update("DELETE FROM chunk_fts WHERE course_id=?", id);
            update("DELETE FROM chunk_index WHERE chunk_id IN (SELECT id FROM chunk WHERE course_id=?)", id);
            update("DELETE FROM chunk WHERE course_id=?", id);
            update("DELETE FROM document_retry WHERE document_id IN "
                    + "(SELECT id FROM document WHERE course_id=?)", id);
            update("DELETE FROM document WHERE course_id=?", id);
            update("DELETE FROM section WHERE task_id IN (SELECT id FROM task WHERE course_id=?)", id);
            update("DELETE FROM section_memory WHERE task_id IN (SELECT id FROM task WHERE course_id=?)", id);
            update("DELETE FROM review_finding WHERE task_id IN (SELECT id FROM task WHERE course_id=?)", id);
            update("DELETE FROM task_event WHERE task_id IN (SELECT id FROM task WHERE course_id=?)", id);
            update("DELETE FROM feedback WHERE task_id IN (SELECT id FROM task WHERE course_id=?)", id);
            update("""
                    DELETE FROM agent_trace WHERE task_id IN (SELECT id FROM task WHERE course_id=?)
                      OR task_id=? OR index_run_id IN (SELECT run_id FROM index_run WHERE job_id IN
                        (SELECT job_id FROM index_job WHERE course_id=?))""",
                    id, "course:" + id, id);
            update("DELETE FROM task WHERE course_id=?", id);
            update("DELETE FROM knowledge_map WHERE course_id=?", id);
            update("DELETE FROM exam_blueprint WHERE course_id=?", id);
            update("DELETE FROM baseline WHERE course_id=?", id);
            update("DELETE FROM upload_chunk WHERE upload_id IN "
                    + "(SELECT upload_id FROM upload_session WHERE course_id=?)", id);
            update("DELETE FROM upload_session WHERE course_id=?", id);
            update("DELETE FROM index_run WHERE job_id IN "
                    + "(SELECT job_id FROM index_job WHERE course_id=?)", id);
            update("DELETE FROM index_job WHERE course_id=?", id);
            update("DELETE FROM import_job WHERE course_id=?", id);
            update("DELETE FROM course WHERE id=?", id);
        });
    }

    // ---------------- document ----------------

    /** 只有已成功解析的同哈希文件才跳过，避免失败固化。 */
    public synchronized boolean existsOkSha(String courseId, String sha) {
        return query("SELECT 1 FROM document WHERE course_id=? AND sha256=? AND status='OK'",
                rs -> 1, courseId, sha).size() > 0;
    }

    public synchronized void insertDocument(DocumentRow d, String sha) {
        update("""
                INSERT INTO document(id,course_id,rel_path,ext,role,pages,raw_chars,clean_chars,
                  low_text_pages,skip_reason,status,est_tokens,sha256,header_footer_lines,duplicate_pages)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                d.id(), d.courseId(), d.relPath(), d.ext(), d.role(), d.pages(), d.rawChars(),
                d.cleanChars(), d.lowTextPages(), d.skipReason(), d.status(), d.estTokens(), sha,
                d.headerFooterLines(), d.duplicatePages());
    }

    /** 导入来源与失败来源键只存内部值；retry_source_key 永不进入 API DTO。 */
    public synchronized void updateDocumentImportSource(String id, String importJobId,
                                                        String retrySourceKey) {
        update("UPDATE document SET import_job_id=?, retry_source_key=? WHERE id=?",
                importJobId, retrySourceKey, id);
    }

    public synchronized void clearDocumentRetrySource(String id) {
        update("UPDATE document SET retry_source_key=NULL WHERE id=?", id);
    }

    public synchronized List<String> listRetrySourceKeys(String courseId) {
        return query("""
                SELECT retry_source_key FROM document
                WHERE course_id=? AND retry_source_key IS NOT NULL""",
                rs -> rs.getString(1), courseId);
    }

    public synchronized List<String> listAllRetrySourceKeys() {
        return query("SELECT retry_source_key FROM document WHERE retry_source_key IS NOT NULL",
                rs -> rs.getString(1));
    }

    /** 重试只替换目标文档：旧片段、索引与 FTS 在一个事务内一并清理。 */
    public synchronized void deleteChunksOfDocument(String documentId) {
        update("DELETE FROM chunk_fts WHERE chunk_id IN "
                + "(SELECT id FROM chunk WHERE document_id=?)", documentId);
        update("DELETE FROM chunk_index WHERE chunk_id IN "
                + "(SELECT id FROM chunk WHERE document_id=?)", documentId);
        update("DELETE FROM chunk WHERE document_id=?", documentId);
    }

    /** 条件更新：仅当前 ERROR 且有来源键的文档可受理重试，重复 key 不会再次增加计数。 */
    public synchronized int markDocumentProcessingForRetry(String documentId) {
        return updateCount("""
                UPDATE document SET status='PROCESSING', retry_count=retry_count+1
                WHERE id=? AND status='ERROR' AND retry_source_key IS NOT NULL""", documentId);
    }

    /** 重试仍失败：保留来源键与计数，只更新可展示的新原因。 */
    public synchronized void markDocumentRetryFailure(String documentId, String reason) {
        update("UPDATE document SET status='ERROR', skip_reason=? WHERE id=?", reason, documentId);
    }

    /** 重试成功/低文本：更新目标文档指标，可选替换真实文件哈希。 */
    public synchronized void updateDocumentParsed(String id, int pages, int rawChars, int cleanChars,
                                                  int lowTextPages, String status, String skipReason,
                                                  int estTokens, int headerFooterLines,
                                                  int duplicatePages, String sha256) {
        update("""
                UPDATE document SET pages=?,raw_chars=?,clean_chars=?,low_text_pages=?,
                  status=?,skip_reason=?,est_tokens=?,header_footer_lines=?,duplicate_pages=?,
                  sha256=COALESCE(?,sha256)
                WHERE id=?""",
                pages, rawChars, cleanChars, lowTextPages, status, skipReason, estTokens,
                headerFooterLines, duplicatePages, sha256, id);
    }

    // ---------------- document retry ----------------

    public synchronized DocumentRetryRow findDocumentRetry(String documentId, String requestKey) {
        return query("SELECT * FROM document_retry WHERE document_id=? AND request_key=?",
                this::mapDocumentRetry, documentId, requestKey).stream().findFirst().orElse(null);
    }

    public synchronized DocumentRetryRow latestDocumentRetry(String documentId) {
        return query("""
                SELECT * FROM document_retry WHERE document_id=?
                ORDER BY created_at DESC, rowid DESC LIMIT 1""",
                this::mapDocumentRetry, documentId).stream().findFirst().orElse(null);
    }

    public synchronized void insertDocumentRetry(DocumentRetryRow retry) {
        update("""
                INSERT INTO document_retry(retry_id,document_id,request_key,status,error,
                  created_at,started_at,finished_at) VALUES(?,?,?,?,?,?,?,?)""",
                retry.retryId(), retry.documentId(), retry.requestKey(), retry.status(),
                retry.error(), retry.createdAt(), retry.startedAt(), retry.finishedAt());
    }

    /** 只允许 RETRYING 收尾，避免启动恢复与迟到执行体互相覆盖。 */
    public synchronized int finishDocumentRetry(String retryId, String status, String error,
                                                Long finishedAt) {
        return updateCount("""
                UPDATE document_retry SET status=?, error=?, finished_at=?
                WHERE retry_id=? AND status='RETRYING'""",
                status, error, finishedAt, retryId);
    }

    public synchronized List<DocumentRetryRow> retryingDocumentRetries() {
        return query("SELECT * FROM document_retry WHERE status='RETRYING' ORDER BY created_at",
                this::mapDocumentRetry);
    }

    /** 启动恢复：无执行体的 RETRYING 转 ERROR，保留来源供再次重试。 */
    public synchronized int recoverRetryingDocuments(long now) {
        return inTransaction(() -> {
            List<DocumentRetryRow> rows = retryingDocumentRetries();
            String reason = "重试中断，请重新重试";
            for (DocumentRetryRow row : rows) {
                finishDocumentRetry(row.retryId(), "ERROR", reason, now);
                update("UPDATE document SET status='ERROR', skip_reason=? "
                                + "WHERE id=? AND status='PROCESSING'", reason, row.documentId());
            }
            return rows.size();
        });
    }

    public synchronized int countDocumentRetries(String documentId) {
        return query("SELECT COUNT(*) c FROM document_retry WHERE document_id=?",
                rs -> rs.getInt("c"), documentId).stream().findFirst().orElse(0);
    }

    public synchronized List<DocumentRow> listDocuments(String courseId) {
        return query("SELECT * FROM document WHERE course_id=? ORDER BY rel_path", this::mapDoc, courseId);
    }

    public synchronized DocumentRow getDocument(String id) {
        List<DocumentRow> list = query("SELECT * FROM document WHERE id=?", this::mapDoc, id);
        return list.isEmpty() ? null : list.get(0);
    }

    public synchronized void updateDocument(String id, int pages, int rawChars, int cleanChars,
                                            int lowTextPages, String status, String skipReason,
                                            int estTokens, int headerFooterLines, int duplicatePages) {
        update("""
                UPDATE document SET pages=?,raw_chars=?,clean_chars=?,low_text_pages=?,
                  status=?,skip_reason=?,est_tokens=?,header_footer_lines=?,duplicate_pages=?
                WHERE id=?""",
                pages, rawChars, cleanChars, lowTextPages, status, skipReason, estTokens,
                headerFooterLines, duplicatePages, id);
    }

    // ---------------- chunk ----------------

    public synchronized void insertChunk(ChunkRow c) {
        update("""
                INSERT INTO chunk(id,document_id,course_id,seq,loc_start,loc_end,loc_kind,heading_path,
                  text,est_tokens,summary,priority) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)""",
                c.id(), c.documentId(), c.courseId(), c.seq(), c.locStart(), c.locEnd(),
                c.locKind(), c.headingPath(), c.text(), c.estTokens(), c.summary(), c.priority());
        update("INSERT INTO chunk_fts(rowid,chunk_id,course_id,text) VALUES(last_insert_rowid(),?,?,?)",
                c.id(), c.courseId(), c.text());
    }

    public synchronized void updateChunkSummary(String chunkId, String summary, String priority) {
        update("UPDATE chunk SET summary=?,priority=? WHERE id=?", summary, priority, chunkId);
    }

    public synchronized List<ChunkRow> listChunks(String courseId) {
        return query("SELECT * FROM chunk WHERE course_id=? ORDER BY heading_path, seq",
                this::mapChunk, courseId);
    }

    public synchronized List<ChunkRow> chunksOfDocument(String documentId) {
        return query("SELECT * FROM chunk WHERE document_id=? ORDER BY seq", this::mapChunk, documentId);
    }

    public synchronized ChunkRow getChunk(String id) {
        List<ChunkRow> list = query("SELECT * FROM chunk WHERE id=?", this::mapChunk, id);
        return list.isEmpty() ? null : list.get(0);
    }

    public synchronized int baselineTokens(String courseId) {
        Integer v = query("SELECT COALESCE(SUM(est_tokens),0) s FROM chunk WHERE course_id=?",
                rs -> rs.getInt("s"), courseId).stream().findFirst().orElse(0);
        return v == null ? 0 : v;
    }

    public synchronized int rawBaselineTokens(String courseId) {
        Double v = query("SELECT COALESCE(SUM(raw_chars),0) s FROM document WHERE course_id=?",
                rs -> rs.getDouble("s"), courseId).stream().findFirst().orElse(0.0);
        return (int) Math.ceil((v == null ? 0 : v) * 0.7);
    }

    /** 按课程检索；关键词少于 3 字回退 LIKE（trigram 无法命中） */
    public synchronized List<ChunkRow> search(String courseId, String query, int limit) {
        String q = query == null ? "" : query.strip();
        if (q.isEmpty()) {
            return query("SELECT * FROM chunk WHERE course_id=? ORDER BY heading_path,seq LIMIT ?",
                    this::mapChunk, courseId, limit);
        }
        if (q.length() >= 3) {
            String match = "\"" + q.replace("\"", "") + "\"";
            List<ChunkRow> hits = query("""
                    SELECT c.* FROM chunk_fts f JOIN chunk c ON c.id=f.chunk_id
                    WHERE f.course_id=? AND chunk_fts MATCH ? LIMIT ?""",
                    this::mapChunk, courseId, match, limit);
            if (!hits.isEmpty()) {
                return hits;
            }
        }
        return query("SELECT * FROM chunk WHERE course_id=? AND text LIKE ? ORDER BY heading_path,seq LIMIT ?",
                this::mapChunk, courseId, "%" + q + "%", limit);
    }

    // ---------------- task ----------------

    public synchronized void insertTask(TaskRow t) {
        if (getCourse(t.courseId()) == null) {
            throw com.examhelper.web.ApiException.notFound("课程不存在");
        }
        update("""
                INSERT INTO task(id,course_id,request,status,error,baseline_tokens,output_path,
                  created_at,finished_at,invite_code,depth,need_practice,scope_json,tokens_used,user_id)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                t.id(), t.courseId(), t.request(), t.status(), t.error(), t.baselineTokens(),
                t.outputPath(), t.createdAt(), t.finishedAt(), t.inviteCode(), t.depth(),
                t.needPractice() ? 1 : 0, t.scopeJson(), t.tokensUsed(), getCourseOwner(t.courseId()));
    }

    public synchronized void setTaskErrorCode(String id, String errorCode) {
        update("UPDATE task SET error_code=? WHERE id=?", errorCode, id);
    }

    /** 原任务续跑：只清除本次运行控制状态，章节、计划、用量及历史记录全部保留。 */
    public synchronized boolean resumeTask(String id) {
        return updateCount("""
                UPDATE task SET status='PENDING',error=NULL,error_code=NULL,finished_at=0,
                  stop_reason=NULL,cancel_requested=0,cancel_requested_at=NULL,
                  pending_stop_reason=NULL,pending_stop_at=NULL
                WHERE id=? AND status IN ('FAILED','PARTIAL')""", id) > 0;
    }

    public synchronized void setTaskStatus(String id, String status, String error) {
        long now = System.currentTimeMillis();
        if ("RUNNING".equals(status) || "PENDING".equals(status) || "PLANNING".equals(status)
                || "RETRIEVING".equals(status) || "LOOP".equals(status) || "ASSEMBLING".equals(status)) {
            update("UPDATE task SET status=?,error=NULL WHERE id=?", status, id);
        } else {
            update("UPDATE task SET status=?,error=?,finished_at=? WHERE id=?", status, error, now, id);
        }
    }

    public synchronized String getTaskOwner(String id) {
        String owner = query("SELECT user_id FROM task WHERE id=?",
                rs -> {
                    String value = rs.getString("user_id");
                    return value == null ? "" : value;
                }, id).stream().findFirst().orElse("");
        return owner.isBlank() ? null : owner;
    }

    public synchronized void requestTaskCancel(String id) {
        requestTaskStopCandidate(id, "USER_STOPPED", true, System.currentTimeMillis());
    }

    public synchronized boolean startPendingTask(String id) {
        return updateCount(
                "UPDATE task SET status='RUNNING',error=NULL WHERE id=? AND status='PENDING'",
                id) > 0;
    }

    public synchronized boolean cancelPendingTask(String id, String reason, boolean userStop,
                                                  long now) {
        int tokensUsed = totalTokens(id).total();
        return updateCount("""
                UPDATE task SET
                  status='PARTIAL',
                  stop_reason=?,
                  error=NULL,
                  cancel_requested=CASE WHEN ?=1 THEN 1 ELSE cancel_requested END,
                  cancel_requested_at=CASE WHEN ?=1 THEN COALESCE(cancel_requested_at, ?)
                                           ELSE cancel_requested_at END,
                  pending_stop_reason=COALESCE(pending_stop_reason, ?),
                  pending_stop_at=COALESCE(pending_stop_at, ?),
                  finished_at=?,
                  tokens_used=?
                WHERE id=? AND status='PENDING'""",
                reason, userStop ? 1 : 0, userStop ? 1 : 0, now, reason, now, now, tokensUsed,
                id) > 0;
    }

    /**
     * 停止候选条件写入：仅 RUNNING 且尚无候选时生效。
     * 用户停止额外记录 cancel_requested/cancel_requested_at；额度与预算只写候选。
     */
    public synchronized int requestTaskStopCandidate(String id, String reason, boolean userStop,
                                                     long now) {
        return updateCount("""
                UPDATE task SET
                  cancel_requested=CASE WHEN ?=1 THEN 1 ELSE cancel_requested END,
                  cancel_requested_at=CASE WHEN ?=1 THEN COALESCE(cancel_requested_at, ?)
                                           ELSE cancel_requested_at END,
                  pending_stop_reason=?, pending_stop_at=?
                WHERE id=? AND status='RUNNING' AND pending_stop_reason IS NULL""",
                userStop ? 1 : 0, userStop ? 1 : 0, now, reason, now, id);
    }

    public synchronized boolean isTaskCancelRequested(String id) {
        return query("SELECT cancel_requested FROM task WHERE id=?",
                rs -> rs.getInt("cancel_requested"), id).stream().findFirst().orElse(0) != 0;
    }

    public synchronized String pendingTaskStopReason(String id) {
        return query("""
                SELECT pending_stop_reason FROM task
                WHERE id=? AND pending_stop_reason IS NOT NULL""",
                rs -> rs.getString(1), id).stream().findFirst().orElse(null);
    }

    public record TaskControlState(boolean cancelRequested, Long cancelRequestedAt,
                                   String pendingStopReason, Long pendingStopAt) {
    }

    /** 刷新后重建中间态：用户是否请求停止、请求时间与内部候选。 */
    public synchronized TaskControlState taskControlState(String id) {
        return query("""
                SELECT cancel_requested, cancel_requested_at, pending_stop_reason, pending_stop_at
                FROM task WHERE id=?""",
                rs -> new TaskControlState(rs.getInt("cancel_requested") != 0,
                        nullableLong(rs, "cancel_requested_at"),
                        rs.getString("pending_stop_reason"),
                        nullableLong(rs, "pending_stop_at")), id)
                .stream().findFirst().orElse(null);
    }

    public synchronized void setTaskStopReason(String id, String reason) {
        update("UPDATE task SET stop_reason=? WHERE id=?", reason, id);
    }

    /**
     * 启动恢复：本进程已无执行体的生成任务。
     */
    public synchronized java.util.List<TaskRow> resumableGenerationTasks() {
        return query("SELECT * FROM task WHERE status IN ('PENDING','RUNNING') ORDER BY created_at",
                this::mapTask);
    }

    /** 生成任务中断终态：只对仍为 PENDING/RUNNING 的任务生效，保留 output_path 与已提交章节。 */
    public synchronized boolean markTaskInterrupted(String id, int tokensUsed, long now) {
        return updateCount("""
                UPDATE task SET status='FAILED', error=?, error_code='TASK_INTERRUPTED',
                  finished_at=?, tokens_used=?, stop_reason=NULL
                WHERE id=? AND status IN ('PENDING','RUNNING')""",
                "进程中断，已保留完成章节", now, tokensUsed, id) > 0;
    }

    /**
     * 生成终态单条条件更新：候选先于终态存在时形成 PARTIAL 并复制唯一原因，
     * 否则按调用方给出的 DONE/FAILED 收尾；DONE/FAILED 不携带 stop_reason。
     * cancel_requested/cancel_requested_at 只由用户停止候选写入，额度/预算候选不得改写。
     */
    public synchronized boolean finishTask(String id, String status, String error,
                                           String fallbackStopReason, int tokensUsed, long now) {
        int rows = updateCount("""
                UPDATE task SET
                  status=CASE WHEN pending_stop_reason IS NOT NULL THEN 'PARTIAL' ELSE ? END,
                  stop_reason=CASE WHEN pending_stop_reason IS NOT NULL THEN pending_stop_reason
                                   WHEN ?='PARTIAL' THEN ? ELSE NULL END,
                  error=CASE WHEN pending_stop_reason IS NOT NULL THEN NULL ELSE ? END,
                  finished_at=?,
                  tokens_used=?
                WHERE id=? AND status='RUNNING'""",
                status, status, fallbackStopReason, error, now, tokensUsed, id);
        return rows > 0;
    }

    public synchronized void setTaskOutput(String id, String path) {
        update("UPDATE task SET output_path=? WHERE id=?", path, id);
    }

    public synchronized void setTaskPlan(String id, String planJson) {
        update("UPDATE task SET plan_json=? WHERE id=?", planJson, id);
    }

    public synchronized String getTaskPlan(String id) {
        // 无计划的历史/中断任务返回 null，不能让 Stream.findFirst 对 null 抛 NPE。
        return query("SELECT plan_json FROM task WHERE id=?",
                rs -> rs.getString("plan_json"), id)
                .stream().filter(java.util.Objects::nonNull).findFirst().orElse(null);
    }

    public synchronized void setTaskScope(String id, String scopeJson, String depth,
                                          boolean needPractice) {
        update("UPDATE task SET scope_json=?,depth=?,need_practice=? WHERE id=?",
                scopeJson, depth, needPractice ? 1 : 0, id);
    }

    public synchronized void setTaskTokensUsed(String id, int tokens) {
        update("UPDATE task SET tokens_used=? WHERE id=?", tokens, id);
    }

    public synchronized void setTaskRewriteCount(String id, int count) {
        update("UPDATE task SET rewrite_count=? WHERE id=?", count, id);
    }

    public synchronized int getTaskRewriteCount(String id) {
        return query("SELECT rewrite_count FROM task WHERE id=?", rs -> rs.getInt(1), id)
                .stream().findFirst().orElse(0);
    }

    public synchronized TaskRow getTask(String id) {
        List<TaskRow> list = query("SELECT * FROM task WHERE id=?", this::mapTask, id);
        return list.isEmpty() ? null : list.get(0);
    }

    public synchronized List<TaskRow> listTasks(String courseId) {
        return query("SELECT * FROM task WHERE course_id=? ORDER BY created_at DESC", this::mapTask, courseId);
    }

    public static boolean terminalTask(String status) {
        return "DONE".equals(status) || "FAILED".equals(status) || "PARTIAL".equals(status);
    }

    /** 删除历史任务不退还用量：user_daily_usage/server_daily_usage 保持不变。 */
    public synchronized void deleteTask(String id) {
        TaskRow task = getTask(id);
        if (task == null) throw com.examhelper.web.ApiException.notFound("任务不存在");
        if (!terminalTask(task.status())) {
            throw com.examhelper.web.ApiException.conflict("TASK_RUNNING", "请先停止任务并等待结束后再删除");
        }
        inTransaction(() -> {
            update("DELETE FROM task_practice_citation WHERE practice_id IN (SELECT practice_id FROM task_practice WHERE task_id=?)", id);
            for (String table : List.of("task_question_usage", "task_practice", "chapter_generation_state",
                    "chapter_practice_plan", "section", "section_memory", "review_finding", "task_event", "feedback", "agent_trace")) {
                update("DELETE FROM " + table + " WHERE task_id=?", id);
            }
            update("DELETE FROM task WHERE id=?", id);
        });
    }

    // ---------------- section ----------------

    public synchronized void insertSection(SectionRow s) {
        update("""
                INSERT INTO section(id,task_id,idx,chapter,html,memory,input_tokens,output_tokens)
                VALUES(?,?,?,?,?,?,?,?)""",
                s.id(), s.taskId(), s.idx(), s.chapter(), s.html(), s.memory(),
                s.inputTokens(), s.outputTokens());
    }

    public synchronized List<SectionRow> listSections(String taskId) {
        return query("SELECT * FROM section WHERE task_id=? ORDER BY idx", rs -> new SectionRow(
                rs.getString("id"), rs.getString("task_id"), rs.getInt("idx"),
                rs.getString("chapter"), rs.getString("html"), rs.getString("memory"),
                rs.getInt("input_tokens"), rs.getInt("output_tokens")), taskId);
    }

    public synchronized void markSectionReview(String taskId, int idx, boolean rewritten) {
        update("UPDATE section SET reviewed=1, rewritten=? WHERE task_id=? AND idx=?",
                rewritten ? 1 : 0, taskId, idx);
    }

    // ---------------- trace ----------------

    public synchronized void insertTrace(TraceRow t) {
        insertTrace(t, null);
    }

    /** 索引调用额外关联执行 run；task_id 与看板键保持原口径不变。 */
    public synchronized void insertTrace(TraceRow t, String indexRunId) {
        update("""
                INSERT INTO agent_trace(task_id,user_id,agent,model,prompt_tokens,cache_hit_tokens,
                  completion_tokens,latency_ms,created_at,chapter,success,error_code,request_id,
                  index_run_id)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                t.taskId(), t.userId(), t.agent(), t.model(), t.promptTokens(),
                t.cacheHitTokens(), t.completionTokens(), t.latencyMs(),
                System.currentTimeMillis(), t.chapter(), t.success() ? 1 : 0,
                t.errorCode(), t.requestId(), indexRunId);
    }

    public synchronized List<TraceRow> listTraces(String taskId) {
        return query("SELECT * FROM agent_trace WHERE task_id=? ORDER BY id", this::mapTrace, taskId);
    }

    public synchronized List<TraceRow> listTracesByCourse(String courseId) {
        return query("""
                SELECT t.* FROM agent_trace t JOIN task k ON k.id=t.task_id
                WHERE k.course_id=? ORDER BY t.id""", this::mapTrace, courseId);
    }

    public synchronized List<com.examhelper.model.Models.TokenGroup> tokenGroups(String taskId,
                                                                                 String dimension) {
        String column = "chapter".equals(dimension) ? "chapter" : "agent";
        return query("""
                SELECT COALESCE(%s,'(未标注)') k, COALESCE(SUM(prompt_tokens),0) p,
                       COALESCE(SUM(cache_hit_tokens),0) c, COALESCE(SUM(completion_tokens),0) o,
                       COUNT(*) n, COALESCE(SUM(latency_ms),0) l
                FROM agent_trace WHERE task_id=? GROUP BY k ORDER BY p DESC""".formatted(column),
                rs -> new com.examhelper.model.Models.TokenGroup(rs.getString("k"),
                        rs.getInt("p"), rs.getInt("c"), rs.getInt("o"), rs.getInt("n"),
                        rs.getLong("l")), taskId);
    }

    public synchronized TokenTotal totalTokens(String taskId) {
        return query("""
                SELECT COALESCE(SUM(prompt_tokens),0) p, COALESCE(SUM(cache_hit_tokens),0) c,
                       COALESCE(SUM(completion_tokens),0) o, COUNT(*) n
                FROM agent_trace WHERE task_id=?""",
                rs -> new TokenTotal(rs.getInt("p"), rs.getInt("c"), rs.getInt("o"), rs.getInt("n")),
                taskId).stream().findFirst().orElse(new TokenTotal(0, 0, 0, 0));
    }

    // ---------------- index / knowledge map ----------------

    public synchronized java.util.Set<String> indexedChunkIds(String courseId) {
        return new java.util.HashSet<>(query("""
                SELECT ci.chunk_id FROM chunk_index ci
                JOIN chunk c ON c.id = ci.chunk_id WHERE c.course_id=?""",
                rs -> rs.getString(1), courseId));
    }

    public synchronized void upsertChunkIndex(String chunkId, String summary,
                                              String knowledgePoints, String priority, String source) {
        update("""
                INSERT INTO chunk_index(chunk_id,summary,knowledge_points,priority,source,indexed_at)
                VALUES(?,?,?,?,?,?)
                ON CONFLICT(chunk_id) DO UPDATE SET summary=excluded.summary,
                  knowledge_points=excluded.knowledge_points, priority=excluded.priority,
                  source=excluded.source, indexed_at=excluded.indexed_at""",
                chunkId, summary, knowledgePoints, priority, source, System.currentTimeMillis());
    }

    public synchronized java.util.Map<String, List<String>> chunkKnowledgePointsByCourse(String courseId) {
        java.util.Map<String, List<String>> result = new java.util.LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT ci.chunk_id, ci.knowledge_points FROM chunk_index ci
                JOIN chunk c ON c.id = ci.chunk_id WHERE c.course_id = ?""")) {
            ps.setString(1, courseId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String chunkId = rs.getString("chunk_id");
                    List<String> points = parseKnowledgePoints(rs.getString("knowledge_points"));
                    if (!points.isEmpty()) {
                        result.put(chunkId, points);
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询知识点失败", e);
        }
        return result;
    }

    public synchronized List<String> chunkKnowledgePoints(String chunkId) {
        return query("SELECT knowledge_points FROM chunk_index WHERE chunk_id = ?",
                rs -> parseKnowledgePoints(rs.getString("knowledge_points")), chunkId)
                .stream().findFirst().orElse(List.of());
    }

    private static List<String> parseKnowledgePoints(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            com.fasterxml.jackson.databind.JsonNode node = com.examhelper.util.Json.MAPPER.readTree(raw);
            if (!node.isArray()) {
                return List.of();
            }
            List<String> points = new ArrayList<>();
            for (com.fasterxml.jackson.databind.JsonNode item : node) {
                String value = item.asText("").strip();
                if (!value.isEmpty() && !points.contains(value)) {
                    points.add(value);
                }
            }
            return List.copyOf(points);
        } catch (Exception ignored) {
            return List.of();
        }
    }

    public synchronized void saveKnowledgeMap(String courseId, String treeJson, int chunkCount,
                                              int estTokens) {
        KnowledgeMapRow latest = latestKnowledgeMap(courseId);
        int version = latest == null ? 1 : latest.version() + 1;
        update("""
                INSERT INTO knowledge_map(course_id,version,tree_json,source,chunk_count,est_tokens,created_at)
                VALUES(?,?,?,?,?,?,?)""",
                courseId, version, treeJson, "RULE", chunkCount, estTokens, System.currentTimeMillis());
        pruneKnowledgeMaps(courseId, 3);
    }

    public synchronized KnowledgeMapRow latestKnowledgeMap(String courseId) {
        List<KnowledgeMapRow> list = query("""
                SELECT * FROM knowledge_map WHERE course_id=? ORDER BY version DESC LIMIT 1""",
                rs -> new KnowledgeMapRow(rs.getString("course_id"), rs.getInt("version"),
                        rs.getString("tree_json"), rs.getString("source"),
                        rs.getInt("chunk_count"), rs.getInt("est_tokens"), rs.getLong("created_at")),
                courseId);
        return list.isEmpty() ? null : list.get(0);
    }

    public synchronized void pruneKnowledgeMaps(String courseId, int keep) {
        update("""
                DELETE FROM knowledge_map WHERE course_id=? AND version NOT IN
                  (SELECT version FROM knowledge_map WHERE course_id=? ORDER BY version DESC LIMIT ?)""",
                courseId, courseId, keep);
    }

    public synchronized void saveExamBlueprint(String courseId, String itemsJson) {
        update("""
                INSERT INTO exam_blueprint(course_id,items_json,created_at) VALUES(?,?,?)
                ON CONFLICT(course_id) DO UPDATE SET items_json=excluded.items_json,
                  created_at=excluded.created_at""",
                courseId, itemsJson, System.currentTimeMillis());
    }

    public synchronized String getExamBlueprint(String courseId) {
        return query("SELECT items_json FROM exam_blueprint WHERE course_id=?",
                rs -> rs.getString("items_json"), courseId).stream().findFirst().orElse(null);
    }

    public synchronized void updateDocumentRole(String docId, String role) {
        update("UPDATE document SET role=? WHERE id=?", role, docId);
    }

    /** 文档内部来源与重试计数；retry_source_key 等存储键不得进入 API DTO。 */
    public synchronized com.examhelper.model.Models.DocumentStorageInfo documentStorageInfo(String id) {
        return query("""
                SELECT retry_source_key, retry_count, import_job_id FROM document WHERE id=?""",
                rs -> new com.examhelper.model.Models.DocumentStorageInfo(
                        rs.getString("retry_source_key"), rs.getInt("retry_count"),
                        rs.getString("import_job_id")), id)
                .stream().findFirst().orElse(null);
    }

    // ---------------- index execution ----------------

    public synchronized com.examhelper.model.Models.IndexJobRow currentIndexJob(String courseId) {
        return query("SELECT * FROM index_job WHERE course_id=? AND is_current=1",
                this::mapIndexJob, courseId).stream().findFirst().orElse(null);
    }

    public synchronized com.examhelper.model.Models.IndexJobRow getIndexJob(String jobId) {
        return query("SELECT * FROM index_job WHERE job_id=?", this::mapIndexJob, jobId)
                .stream().findFirst().orElse(null);
    }

    public synchronized com.examhelper.model.Models.IndexRunRow getIndexRun(String runId) {
        return query("SELECT * FROM index_run WHERE run_id=?", this::mapIndexRun, runId)
                .stream().findFirst().orElse(null);
    }

    public synchronized com.examhelper.model.Models.IndexRunRow runningIndexRun(String jobId) {
        return query("SELECT * FROM index_run WHERE job_id=? AND status='RUNNING'",
                this::mapIndexRun, jobId).stream().findFirst().orElse(null);
    }

    public synchronized int nextIndexRunSeq(String jobId) {
        return query("SELECT COALESCE(MAX(run_seq),0)+1 s FROM index_run WHERE job_id=?",
                rs -> rs.getInt("s"), jobId).stream().findFirst().orElse(1);
    }

    public synchronized java.util.List<com.examhelper.model.Models.IndexJobRow> runningIndexJobs() {
        return query("SELECT * FROM index_job WHERE status='RUNNING' ORDER BY created_at",
                this::mapIndexJob);
    }

    /**
     * 启动恢复：把无执行体的 RUNNING job/run 单事务标记 INTERRUPTED。
     * 保留计数、phase、mapVersion、lastError、快照版本与停止候选；
     * finishedAt/stopReason 不写，禁止伪造停止生效。
     */
    public synchronized boolean markIndexInterrupted(String jobId, String runId, long now) {
        return inTransaction(() -> {
            int runRows = updateCount("""
                    UPDATE index_run SET status='INTERRUPTED'
                    WHERE run_id=? AND job_id=? AND status='RUNNING'""", runId, jobId);
            if (runRows == 0) {
                throw new IllegalStateException("INDEX_RUN_NOT_RUNNING");
            }
            int jobRows = updateCount("""
                    UPDATE index_job SET status='INTERRUPTED', updated_at=?
                    WHERE job_id=? AND status='RUNNING'""", now, jobId);
            if (jobRows == 0) {
                throw new IllegalStateException("INDEX_JOB_NOT_RUNNING");
            }
            return true;
        });
    }

    /** 索引用量按逻辑 job 跨 run 累计：每批实际用量原子叠加，新建 run 不清零。 */
    public synchronized void addIndexJobTokensUsed(String jobId, int delta) {
        if (delta <= 0) {
            return;
        }
        update("UPDATE index_job SET tokens_used=tokens_used+? WHERE job_id=?", delta, jobId);
    }

    public synchronized int indexJobTraceTokens(String jobId) {
        return query("""
                SELECT COALESCE(SUM(prompt_tokens+completion_tokens),0) t FROM agent_trace
                WHERE index_run_id IN (SELECT run_id FROM index_run WHERE job_id=?)""",
                rs -> rs.getInt("t"), jobId).stream().findFirst().orElse(0);
    }

    /** 续跑准入时按 job 关联 trace 重新对账用量，但不把已记录用量降为虚低值。 */
    public synchronized void reconcileIndexJobTokensUsed(String jobId) {
        update("UPDATE index_job SET tokens_used=MAX(tokens_used, ?) WHERE job_id=?",
                indexJobTraceTokens(jobId), jobId);
    }

    public synchronized void createIndexJob(String jobId, String courseId, String ownerId,
                                            int totalChunks, int processedChunks, int totalFiles,
                                            int processedFiles, int tokenBudget, String mode,
                                            long now) {

        update("""
                INSERT INTO index_job(job_id,course_id,owner_id,is_current,status,phase,
                  total_chunks,processed_chunks,total_files,processed_files,failed_files,
                  current_file_overflow,batch_index,batch_count,map_version,map_complete,mode,
                  token_budget,tokens_used,snapshot_revision,created_at,updated_at)
                VALUES(?,?,?,1,'RUNNING','CHUNK_INDEX',?,?,?,?,0,0,0,0,0,0,?,?,0,0,?,?)""",
                jobId, courseId, ownerId, totalChunks, processedChunks, totalFiles,
                processedFiles, mode, tokenBudget, now, now);
    }

    public synchronized void createIndexRun(String runId, String jobId, int runSeq,
                                            String resumedFromRunId, int startProcessed,
                                            long now) {
        update("""
                INSERT INTO index_run(run_id,job_id,run_seq,resumed_from_run_id,status,phase,
                  start_processed,run_processed,failed_batches,prompt_tokens,completion_tokens,
                  started_at,stop_requested)
                VALUES(?,?,?,?,'RUNNING','CHUNK_INDEX',?,0,0,0,0,?,0)""",
                runId, jobId, runSeq, resumedFromRunId, startProcessed, now);
    }

    public synchronized void markIndexJobCurrentRun(String jobId, String runId, long now) {
        update("UPDATE index_job SET current_run_id=?, updated_at=? WHERE job_id=?",
                runId, now, jobId);
    }

    public synchronized int retireIndexJob(String jobId, long now) {
        return updateCount("UPDATE index_job SET is_current=0, updated_at=? "
                + "WHERE job_id=? AND is_current=1", now, jobId);
    }

    public synchronized void resetIndexJobForNewRun(String jobId, String runId, int totalChunks,
                                                    int processedChunks, int totalFiles,
                                                    int processedFiles, int tokenBudget,
                                                    String mode, long now) {
        update("""
                UPDATE index_job SET current_run_id=?, status='RUNNING', phase='CHUNK_INDEX',
                  total_chunks=?, processed_chunks=?, total_files=?, processed_files=?,
                  current_files_json=NULL, current_file_overflow=0, batch_index=0, batch_count=0,
                  map_complete=0, mode=?, token_budget=?, stop_reason=NULL, last_error=NULL,
                  finished_at=NULL, updated_at=? WHERE job_id=?""",
                runId, totalChunks, processedChunks, totalFiles, processedFiles, mode,
                tokenBudget, now, jobId);
    }

    /** 首个停止候选：仅在 RUNNING 且尚无候选时写入，返回受影响行数。 */
    public synchronized int requestIndexStop(String runId, String reason, long now) {
        return requestIndexStopCandidate(runId, reason, "USER_STOPPED".equals(reason), now);
    }

    /** 用户停止记录 stop_requested；额度/预算候选只写 pending_stop_reason。 */
    public synchronized int requestIndexStopCandidate(String runId, String reason, boolean userStop,
                                                      long now) {
        return updateCount("""
                UPDATE index_run SET
                  stop_requested=CASE WHEN ?=1 THEN 1 ELSE stop_requested END,
                  pending_stop_reason=?, pending_stop_at=?
                WHERE run_id=? AND status='RUNNING' AND pending_stop_reason IS NULL""",
                userStop ? 1 : 0, reason, now, runId);
    }

    public synchronized boolean hasPendingIndexStop(String runId) {
        return query("""
                SELECT pending_stop_reason FROM index_run
                WHERE run_id=? AND status='RUNNING'""",
                rs -> rs.getString(1), runId).stream().anyMatch(java.util.Objects::nonNull);
    }

    public synchronized String pendingIndexStopReason(String runId) {
        return query("""
                SELECT pending_stop_reason FROM index_run
                WHERE run_id=? AND pending_stop_reason IS NOT NULL""",
                rs -> rs.getString(1), runId).stream().findFirst().orElse(null);
    }

    public synchronized long saveIndexBatchStart(String jobId, String runId, String phase,
                                                 int batchIndex, int batchCount,
                                                 String currentFilesJson, int overflow,
                                                 int totalChunks, int processedChunks,
                                                 int totalFiles, int processedFiles,
                                                 int failedFiles, long now) {
        return inTransaction(() -> {
            int jobRows = updateCount("""
                    UPDATE index_job SET phase=?, batch_index=?, batch_count=?, current_files_json=?,
                      current_file_overflow=?, total_chunks=?, processed_chunks=?, total_files=?,
                      processed_files=?, failed_files=?, snapshot_revision=snapshot_revision+1,
                      snapshot_saved_at=?, updated_at=? WHERE job_id=? AND status='RUNNING'""",
                    phase, batchIndex, batchCount, currentFilesJson, overflow, totalChunks,
                    processedChunks, totalFiles, processedFiles, failedFiles, now, now, jobId);
            if (jobRows == 0) {
                throw new IllegalStateException("INDEX_NOT_RUNNING");
            }
            int runRows = updateCount(
                    "UPDATE index_run SET phase=? WHERE run_id=? AND status='RUNNING'",
                    phase, runId);
            if (runRows == 0) {
                throw new IllegalStateException("INDEX_RUN_NOT_RUNNING");
            }
            return snapshotRevision(jobId);
        });
    }

    public synchronized long saveIndexBatchDone(String jobId, String runId, int processedChunks,
                                                int totalFiles, int processedFiles,
                                                int failedFiles, int runProcessed,
                                                int failedBatches, int promptTokens,
                                                int completionTokens, String lastError, long now) {
        return inTransaction(() -> {
            int jobRows = updateCount("""
                    UPDATE index_job SET processed_chunks=?, total_files=?, processed_files=?,
                      failed_files=?, snapshot_revision=snapshot_revision+1,
                      snapshot_saved_at=?, last_error=COALESCE(?, last_error), updated_at=?
                    WHERE job_id=? AND status='RUNNING'""",
                    processedChunks, totalFiles, processedFiles, failedFiles, now, lastError,
                    now, jobId);
            if (jobRows == 0) {
                throw new IllegalStateException("INDEX_NOT_RUNNING");
            }
            int runRows = updateCount("""
                    UPDATE index_run SET run_processed=?, failed_batches=?, prompt_tokens=?,
                      completion_tokens=?, last_error=COALESCE(?, last_error)
                    WHERE run_id=? AND status='RUNNING'""",
                    runProcessed, failedBatches, promptTokens, completionTokens, lastError, runId);
            if (runRows == 0) {
                throw new IllegalStateException("INDEX_RUN_NOT_RUNNING");
            }
            return snapshotRevision(jobId);
        });
    }

    public synchronized long saveIndexPhase(String jobId, String runId, String phase, String mode,
                                            long now) {
        return inTransaction(() -> {
            int jobRows = updateCount("""
                    UPDATE index_job SET phase=?, mode=?, snapshot_revision=snapshot_revision+1,
                      snapshot_saved_at=?, updated_at=? WHERE job_id=? AND status='RUNNING'""",
                    phase, mode, now, now, jobId);
            if (jobRows == 0) {
                throw new IllegalStateException("INDEX_NOT_RUNNING");
            }
            int runRows = updateCount(
                    "UPDATE index_run SET phase=? WHERE run_id=? AND status='RUNNING'",
                    phase, runId);
            if (runRows == 0) {
                throw new IllegalStateException("INDEX_RUN_NOT_RUNNING");
            }
            return snapshotRevision(jobId);
        });
    }

    /**
     * 终态条件更新：run 与 job 都必须仍为 RUNNING 才提交，
     * 受影响行数决定竞态胜者；返回 false 表示已被其他终态写入抢先。
     * 候选先于终态存在时单事务内形成 PARTIAL 并复制唯一原因；
     * 否则按调用方给出的 DONE/FAILED 收尾，二者不携带 stop_reason。
     */
    public synchronized boolean finishIndex(String runId, String jobId, String status,
                                            String phase, String stopReason, String lastError,
                                            int processedChunks, int totalFiles,
                                            int processedFiles, int failedFiles,
                                            int runProcessed, int failedBatches,
                                            int promptTokens, int completionTokens,
                                            int mapVersion, boolean mapComplete, long now) {
        return inTransaction(() -> {
            int runRows = updateCount("""
                    UPDATE index_run SET
                      status=CASE WHEN pending_stop_reason IS NOT NULL THEN 'PARTIAL' ELSE ? END,
                      phase=CASE WHEN pending_stop_reason IS NOT NULL THEN 'STOPPED' ELSE ? END,
                      stop_reason=CASE WHEN pending_stop_reason IS NOT NULL
                                       THEN pending_stop_reason
                                       WHEN ?='PARTIAL' THEN ? ELSE NULL END,
                      last_error=?, run_processed=?, failed_batches=?, prompt_tokens=?,
                      completion_tokens=?, finished_at=?
                    WHERE run_id=? AND status='RUNNING'""",
                    status, phase, status, stopReason, lastError, runProcessed, failedBatches,
                    promptTokens, completionTokens, now, runId);
            if (runRows == 0) {
                return false;
            }
            int jobRows = updateCount("""
                    UPDATE index_job SET
                      status=CASE WHEN (SELECT pending_stop_reason FROM index_run
                                         WHERE run_id=?) IS NOT NULL
                                  THEN 'PARTIAL' ELSE ? END,
                      phase=CASE WHEN (SELECT pending_stop_reason FROM index_run
                                        WHERE run_id=?) IS NOT NULL
                                 THEN 'STOPPED' ELSE ? END,
                      stop_reason=CASE WHEN (SELECT pending_stop_reason FROM index_run
                                              WHERE run_id=?) IS NOT NULL
                                       THEN (SELECT pending_stop_reason FROM index_run
                                              WHERE run_id=?)
                                       WHEN ?='PARTIAL' THEN ? ELSE NULL END,
                      last_error=?, processed_chunks=?, total_files=?, processed_files=?,
                      failed_files=?, map_version=?,
                      map_complete=CASE WHEN (SELECT pending_stop_reason FROM index_run
                                               WHERE run_id=?) IS NOT NULL THEN 0 ELSE ? END,
                      finished_at=?,
                      snapshot_revision=snapshot_revision+1, snapshot_saved_at=?, updated_at=?
                    WHERE job_id=? AND status='RUNNING'""",
                    runId, status, runId, phase, runId, runId, status, stopReason, lastError,
                    processedChunks, totalFiles, processedFiles, failedFiles, mapVersion,
                    runId, mapComplete ? 1 : 0, now, now, now, jobId);
            if (jobRows == 0) {
                throw new IllegalStateException("INDEX_TERMINAL_CONFLICT");
            }
            return true;
        });
    }

    public synchronized int countIndexTotalFiles(String courseId) {
        return query("SELECT COUNT(DISTINCT document_id) c FROM chunk WHERE course_id=?",
                rs -> rs.getInt("c"), courseId).stream().findFirst().orElse(0);
    }

    public synchronized int countIndexProcessedFiles(String courseId) {
        return query("""
                SELECT COUNT(*) c FROM (
                  SELECT c.document_id FROM chunk c WHERE c.course_id=?
                  GROUP BY c.document_id
                  HAVING SUM(CASE WHEN EXISTS
                    (SELECT 1 FROM chunk_index ci WHERE ci.chunk_id=c.id) THEN 1 ELSE 0 END)
                    = COUNT(*)
                )""", rs -> rs.getInt("c"), courseId).stream().findFirst().orElse(0);
    }

    private long snapshotRevision(String jobId) {
        return query("SELECT snapshot_revision FROM index_job WHERE job_id=?",
                rs -> rs.getLong(1), jobId).stream().findFirst().orElse(0L);
    }

    // ---------------- import job ----------------

    public synchronized void insertImportJob(ImportJobRow j) {
        update("""
                INSERT INTO import_job(id,course_id,phase,status,total,done,failed,started_at,finished_at,error)
                VALUES(?,?,?,?,?,?,?,?,?,?)""",
                j.id(), j.courseId(), j.phase(), j.status(), j.total(), j.done(), j.failed(),
                j.startedAt(), j.finishedAt(), j.error());
    }

    public synchronized void updateImportJob(String id, String phase, String status, int total,
                                             int done, int failed, String error, boolean finished) {
        update("""
                UPDATE import_job SET phase=?,status=?,total=?,done=?,failed=?,error=?,
                  finished_at=? WHERE id=?""",
                phase, status, total, done, failed, error,
                finished ? System.currentTimeMillis() : 0L, id);
    }

    public synchronized ImportJobRow latestImportJob(String courseId) {
        List<ImportJobRow> list = query(
                "SELECT * FROM import_job WHERE course_id=? ORDER BY started_at DESC LIMIT 1",
                this::mapImportJob, courseId);
        return list.isEmpty() ? null : list.get(0);
    }

    /** 分片合并路径专用：import_job 与 upload_session 的关联在同一事务中落库。 */
    public synchronized void insertUploadImportJob(ImportJobRow j, String uploadSessionId) {
        update("""
                INSERT INTO import_job(id,course_id,phase,status,total,done,failed,started_at,
                  finished_at,error,upload_session_id) VALUES(?,?,?,?,?,?,?,?,?,?,?)""",
                j.id(), j.courseId(), j.phase(), j.status(), j.total(), j.done(), j.failed(),
                j.startedAt(), j.finishedAt(), j.error(), uploadSessionId);
    }

    public synchronized ImportJobRow getImportJob(String id) {
        return query("SELECT * FROM import_job WHERE id=?", this::mapImportJob, id)
                .stream().findFirst().orElse(null);
    }

    // ---------------- upload session ----------------

    /** 分片确认结果：duplicate 表示同序号同哈希重复提交；conflict 表示同序号不同内容。 */
    public record ChunkConfirmResult(boolean duplicate, boolean conflict, int receivedChunks) {
    }

    public synchronized void insertUploadSession(UploadSessionRow s) {
        if (getCourse(s.courseId()) == null) throw com.examhelper.web.ApiException.notFound("课程不存在");
        update("""
                INSERT INTO upload_session(upload_id,course_id,owner_id,client_token,file_name,
                  file_size,last_modified,chunk_size,total_chunks,received_chunks,status,
                  archive_sha256,import_job_id,error,created_at,updated_at,expires_at,completed_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                s.uploadId(), s.courseId(), s.ownerId(), s.clientToken(), s.fileName(),
                s.fileSize(), s.lastModified(), s.chunkSize(), s.totalChunks(),
                s.receivedChunks(), s.status(), s.archiveSha256(), s.importJobId(), s.error(),
                s.createdAt(), s.updatedAt(), s.expiresAt(), s.completedAt());
    }

    public synchronized UploadSessionRow getUploadSession(String uploadId) {
        return query("SELECT * FROM upload_session WHERE upload_id=?", this::mapUploadSession,
                uploadId).stream().findFirst().orElse(null);
    }

    public synchronized UploadSessionRow findUploadSession(String courseId, String ownerId,
                                                           String clientToken) {
        return query("""
                SELECT * FROM upload_session WHERE course_id=? AND owner_id=? AND client_token=?""",
                this::mapUploadSession, courseId, ownerId, clientToken)
                .stream().findFirst().orElse(null);
    }

    /** 列表只暴露当前课程、当前所有者的 UPLOADING/MERGING 概要。 */
    public synchronized List<UploadSessionRow> listActiveUploadSessions(String courseId,
                                                                        String ownerId) {
        return query("""
                SELECT * FROM upload_session WHERE course_id=? AND owner_id=?
                  AND status IN ('UPLOADING','MERGING') ORDER BY updated_at DESC""",
                this::mapUploadSession, courseId, ownerId);
    }

    public synchronized List<String> listUploadSessionIds(String courseId) {
        return query("SELECT upload_id FROM upload_session WHERE course_id=?",
                rs -> rs.getString(1), courseId);
    }

    public synchronized List<UploadSessionRow> listExpiredUploadSessions(long now, int limit) {
        return query("""
                SELECT * FROM upload_session WHERE status='UPLOADING' AND expires_at<=?
                ORDER BY expires_at LIMIT ?""", this::mapUploadSession, now, limit);
    }

    public synchronized List<UploadSessionRow> listMergingUploadSessions() {
        return query("SELECT * FROM upload_session WHERE status='MERGING' ORDER BY updated_at",
                this::mapUploadSession);
    }

    /** 条件更新：只有仍为 UPLOADING 且已过期的会话才转 EXPIRED，并清掉分片行。 */
    public synchronized boolean expireUploadSession(String uploadId, long now) {
        return inTransaction(() -> {
            int rows = updateCount("""
                    UPDATE upload_session SET status='EXPIRED', updated_at=?
                    WHERE upload_id=? AND status='UPLOADING' AND expires_at<=?""",
                    now, uploadId, now);
            if (rows == 0) {
                return false;
            }
            deleteUploadChunks(uploadId);
            return true;
        });
    }

    /** 全部片到齐后置 MERGING；受影响行数决定并发 complete 的胜者。 */
    public synchronized int markUploadMerging(String uploadId, long now) {
        return updateCount("""
                UPDATE upload_session SET status='MERGING', error=NULL, updated_at=?
                WHERE upload_id=? AND status='UPLOADING'
                  AND received_chunks=total_chunks""", now, uploadId);
    }

    /** 合并失败回退为可继续上传/重试的 UPLOADING，保留分片与已记录的整包哈希。 */
    public synchronized int revertUploadToUploading(String uploadId, String error,
                                                     long expiresAt, long now) {
        return updateCount("""
                UPDATE upload_session SET status='UPLOADING', error=?, updated_at=?,
                  expires_at=?, completed_at=NULL
                WHERE upload_id=? AND status='MERGING'""",
                error, now, expiresAt, uploadId);
    }

    public synchronized void clearUploadArchiveSha(String uploadId, long now) {
        update("UPDATE upload_session SET archive_sha256=NULL, updated_at=? WHERE upload_id=?",
                now, uploadId);
    }

    public synchronized int completeUploadSession(String uploadId, String importJobId,
                                                  String archiveSha256, long now) {
        return updateCount("""
                UPDATE upload_session SET status='COMPLETED', import_job_id=?, archive_sha256=?,
                  error=NULL, updated_at=?, completed_at=?, expires_at=?
                WHERE upload_id=? AND status='MERGING'""",
                importJobId, archiveSha256, now, now, now, uploadId);
    }

    /** 启动恢复：无 importJobId 的 MERGING 恢复为可重新完成，并记录可复核的整包哈希。 */
    public synchronized int resumeMergingUpload(String uploadId, String archiveSha256,
                                                 long expiresAt, long now) {
        return updateCount("""
                UPDATE upload_session SET status='UPLOADING', archive_sha256=COALESCE(?, archive_sha256),
                  updated_at=?, expires_at=?
                WHERE upload_id=? AND status='MERGING' AND import_job_id IS NULL""",
                archiveSha256, now, expiresAt, uploadId);
    }

    /** 启动恢复：MERGING 但已有 importJobId（事务已提交）的会话修正为 COMPLETED。 */
    public synchronized int finalizeMergingWithJob(String uploadId, long now) {
        return updateCount("""
                UPDATE upload_session SET status='COMPLETED', updated_at=?, completed_at=?
                WHERE upload_id=? AND status='MERGING' AND import_job_id IS NOT NULL""",
                now, now, uploadId);
    }

    public synchronized void insertUploadChunk(UploadChunkRow c) {
        update("""
                INSERT INTO upload_chunk(upload_id,chunk_index,size,sha256,storage_key,confirmed_at)
                VALUES(?,?,?,?,?,?)""",
                c.uploadId(), c.chunkIndex(), c.size(), c.sha256(), c.storageKey(),
                c.confirmedAt());
    }

    public synchronized UploadChunkRow getUploadChunk(String uploadId, int chunkIndex) {
        return query("SELECT * FROM upload_chunk WHERE upload_id=? AND chunk_index=?",
                this::mapUploadChunk, uploadId, chunkIndex).stream().findFirst().orElse(null);
    }

    public synchronized List<UploadChunkRow> listUploadChunks(String uploadId) {
        return query("SELECT * FROM upload_chunk WHERE upload_id=? ORDER BY chunk_index",
                this::mapUploadChunk, uploadId);
    }

    public synchronized int countUploadChunks(String uploadId) {
        return query("SELECT COUNT(*) c FROM upload_chunk WHERE upload_id=?",
                rs -> rs.getInt("c"), uploadId).stream().findFirst().orElse(0);
    }

    public synchronized void deleteUploadChunks(String uploadId) {
        update("DELETE FROM upload_chunk WHERE upload_id=?", uploadId);
    }

    /** 重复确认或页面轮询式续传不增加计数，但仍刷新会话过期时间。 */
    public synchronized void touchUploadSession(String uploadId, long now, long expiresAt) {
        update("""
                UPDATE upload_session SET updated_at=?, expires_at=?
                WHERE upload_id=? AND status='UPLOADING'""", now, expiresAt, uploadId);
    }

    /**
     * 分片登记：分片行与 received_chunks 快表在同一事务内写入，计数以 COUNT 回填。
     * 同序号同哈希返回 duplicate 且不改计数；同序号不同哈希返回 conflict 且不覆盖。
     * 会话状态不是 UPLOADING 时抛出 {@code UPLOAD_SESSION_NOT_UPLOADING} 并回滚。
     */
    public synchronized ChunkConfirmResult confirmUploadChunk(UploadChunkRow chunk, long expiresAt,
                                                              long now) {
        return inTransaction(() -> {
            UploadChunkRow existing = getUploadChunk(chunk.uploadId(), chunk.chunkIndex());
            if (existing != null) {
                if (!existing.sha256().equalsIgnoreCase(chunk.sha256())) {
                    return new ChunkConfirmResult(false, true,
                            countUploadChunks(chunk.uploadId()));
                }
                return new ChunkConfirmResult(true, false, countUploadChunks(chunk.uploadId()));
            }
            insertUploadChunk(chunk);
            int rows = updateCount("""
                    UPDATE upload_session SET
                      received_chunks=(SELECT COUNT(*) FROM upload_chunk WHERE upload_id=?),
                      updated_at=?, expires_at=?
                    WHERE upload_id=? AND status='UPLOADING'""",
                    chunk.uploadId(), now, expiresAt, chunk.uploadId());
            if (rows == 0) {
                throw new IllegalStateException("UPLOAD_SESSION_NOT_UPLOADING");
            }
            return new ChunkConfirmResult(false, false, countUploadChunks(chunk.uploadId()));
        });
    }

    /** 单文件重试进行中属于课程内容变更；批次 7 才会写入 RETRYING。 */
    public synchronized boolean hasActiveDocumentRetry(String courseId) {
        return !query("""
                SELECT 1 FROM document_retry r
                JOIN document d ON d.id=r.document_id
                WHERE d.course_id=? AND r.status='RETRYING' LIMIT 1""",
                rs -> 1, courseId).isEmpty();
    }

    // ---------------- review finding ----------------

    public synchronized void insertReviewFinding(com.examhelper.model.Models.ReviewFindingRow f) {
        update("""
                INSERT INTO review_finding(id,task_id,chapter,rule,severity,slot,message,
                  source,resolved,created_at) VALUES(?,?,?,?,?,?,?,?,?,?)""",
                f.id(), f.taskId(), f.chapter(), f.rule(), f.severity(), f.slot(), f.message(),
                f.source(), f.resolved() ? 1 : 0, f.createdAt());
    }

    public synchronized List<com.examhelper.model.Models.ReviewFindingRow> listReviewFindings(
            String taskId) {
        return query("SELECT * FROM review_finding WHERE task_id=? ORDER BY created_at, id",
                rs -> new com.examhelper.model.Models.ReviewFindingRow(
                        rs.getString("id"), rs.getString("task_id"), rs.getString("chapter"),
                        rs.getString("rule"), rs.getString("severity"), rs.getString("slot"),
                        rs.getString("message"), rs.getString("source"),
                        rs.getInt("resolved") != 0, rs.getLong("created_at")), taskId);
    }

    public synchronized void resolveFinding(String id) {
        update("UPDATE review_finding SET resolved=1 WHERE id=?", id);
    }

    // ---------------- task event ----------------

    public synchronized void insertTaskEvent(String taskId, String phase, String status,
                                             String message, long latencyMs) {
        update("""
                INSERT INTO task_event(task_id,phase,status,message,latency_ms,created_at)
                VALUES(?,?,?,?,?,?)""",
                taskId, phase, status, message, latencyMs, System.currentTimeMillis());
    }

    public synchronized List<TaskEventRow> listTaskEvents(String taskId) {
        return query("SELECT * FROM task_event WHERE task_id=? ORDER BY id", rs -> new TaskEventRow(
                rs.getLong("id"), rs.getString("task_id"), rs.getString("phase"),
                rs.getString("status"), rs.getString("message"), rs.getLong("latency_ms"),
                rs.getLong("created_at")), taskId);
    }

    // ---------------- user ----------------

    public synchronized void insertUser(com.examhelper.model.Models.UserRow u) {
        update("""
                INSERT INTO user(id,username,display_name,password_hash,role,status,
                  daily_budget_tokens,bonus_tokens,invite_code,created_at,last_login_at,
                  last_login_ip_hash,failed_login_count,locked_until)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                u.id(), u.username(), u.displayName(), u.passwordHash(), u.role(), u.status(),
                u.dailyBudgetTokens(), u.bonusTokens(), u.inviteCode(), u.createdAt(),
                u.lastLoginAt(), u.lastLoginIpHash(), u.failedLoginCount(), u.lockedUntil());
    }

    public synchronized com.examhelper.model.Models.UserRow getUserById(String id) {
        return query("SELECT * FROM user WHERE id=?", this::mapUser, id)
                .stream().findFirst().orElse(null);
    }

    /** username 必须已按小写规范化。 */
    public synchronized com.examhelper.model.Models.UserRow getUserByUsername(String username) {
        return query("SELECT * FROM user WHERE username=?", this::mapUser, username)
                .stream().findFirst().orElse(null);
    }

    public synchronized List<com.examhelper.model.Models.UserRow> listUsers(int limit, int offset) {
        return query("SELECT * FROM user ORDER BY created_at DESC LIMIT ? OFFSET ?",
                this::mapUser, limit, offset);
    }

    public synchronized int countUsers() {
        return query("SELECT COUNT(*) c FROM user", rs -> rs.getInt("c"))
                .stream().findFirst().orElse(0);
    }

    public synchronized List<com.examhelper.model.Models.UserRow> searchUsers(
            String keyword, String status, int limit, int offset) {
        StringBuilder sql = new StringBuilder("SELECT * FROM user WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (keyword != null && !keyword.isBlank()) {
            sql.append(" AND (username LIKE ? OR display_name LIKE ?)");
            String like = "%" + keyword.strip() + "%";
            args.add(like);
            args.add(like);
        }
        if (status != null && !status.isBlank()) {
            sql.append(" AND status=?");
            args.add(status);
        }
        sql.append(" ORDER BY created_at DESC LIMIT ? OFFSET ?");
        args.add(limit);
        args.add(offset);
        return query(sql.toString(), this::mapUser, args.toArray());
    }

    public synchronized int countUsersFiltered(String keyword, String status) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) c FROM user WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (keyword != null && !keyword.isBlank()) {
            sql.append(" AND (username LIKE ? OR display_name LIKE ?)");
            String like = "%" + keyword.strip() + "%";
            args.add(like);
            args.add(like);
        }
        if (status != null && !status.isBlank()) {
            sql.append(" AND status=?");
            args.add(status);
        }
        return query(sql.toString(), rs -> rs.getInt("c"), args.toArray())
                .stream().findFirst().orElse(0);
    }

    public synchronized void updateUserLoginSuccess(String id, long now, String ipHash) {
        update("""
                UPDATE user SET last_login_at=?, last_login_ip_hash=?, failed_login_count=0,
                  locked_until=NULL WHERE id=?""", now, ipHash, id);
    }

    public synchronized void updateUserLoginFailure(String id, int failed, Long lockedUntil) {
        update("UPDATE user SET failed_login_count=?, locked_until=? WHERE id=?",
                failed, lockedUntil, id);
    }

    public synchronized void updateUserBudget(String id, long budget) {
        update("UPDATE user SET daily_budget_tokens=? WHERE id=?", budget, id);
    }

    public synchronized void updateUserStatus(String id, String status) {
        update("UPDATE user SET status=? WHERE id=?", status, id);
    }


    // ---------------- session ----------------

    public synchronized void insertSession(com.examhelper.model.Models.SessionRow s) {
        update("""
                INSERT INTO session(id_hash,user_id,created_at,last_seen_at,expires_at,revoked)
                VALUES(?,?,?,?,?,?)""",
                s.idHash(), s.userId(), s.createdAt(), s.lastSeenAt(), s.expiresAt(),
                s.revoked() ? 1 : 0);
    }

    public synchronized com.examhelper.model.Models.SessionRow findSession(String idHash) {
        return query("SELECT * FROM session WHERE id_hash=?", rs -> new com.examhelper.model.Models.SessionRow(
                        rs.getString("id_hash"), rs.getString("user_id"),
                        rs.getLong("created_at"), rs.getLong("last_seen_at"),
                        rs.getLong("expires_at"), rs.getInt("revoked") != 0), idHash)
                .stream().findFirst().orElse(null);
    }

    public synchronized void touchSession(String idHash, long now) {
        update("UPDATE session SET last_seen_at=? WHERE id_hash=?", now, idHash);
    }

    public synchronized void revokeSession(String idHash) {
        update("UPDATE session SET revoked=1 WHERE id_hash=?", idHash);
    }

    public synchronized void revokeUserSessions(String userId) {
        update("UPDATE session SET revoked=1 WHERE user_id=? AND revoked=0", userId);
    }

    public synchronized void deleteExpiredSessions(long now) {
        update("DELETE FROM session WHERE expires_at < ? OR revoked=1", now);
    }

    // ---------------- invite ----------------

    public synchronized void insertInvite(com.examhelper.model.Models.InviteRow i) {
        update("""
                INSERT INTO invite(code,bonus_tokens,status,expires_at,created_by,used_by,
                  used_at,batch_id,created_at,daily_token_limit,used_today,date)
                VALUES(?,?,?,?,?,?,?,?,?,?,0,NULL)""",
                i.code(), i.bonusTokens(), i.status(), i.expiresAt(), i.createdBy(), i.usedBy(),
                i.usedAt(), i.batchId(), i.createdAt(), i.bonusTokens());
    }

    public synchronized com.examhelper.model.Models.InviteRow getInvite(String code) {
        return query("SELECT * FROM invite WHERE code=?", rs -> new com.examhelper.model.Models.InviteRow(
                        rs.getString("code"), rs.getLong("bonus_tokens"),
                        rs.getString("status"), nullableLong(rs, "expires_at"),
                        rs.getString("created_by"), rs.getString("used_by"),
                        nullableLong(rs, "used_at"), rs.getString("batch_id"),
                        rs.getLong("created_at")), code)
                .stream().findFirst().orElse(null);
    }

    /** 条件更新：只有 UNUSED 才能兑换成功，返回受影响行数。 */
    public synchronized int markInviteUsed(String code, String userId, long now) {
        return updateCount("""
                UPDATE invite SET status='USED', used_by=?, used_at=?
                WHERE code=? AND status='UNUSED'""", userId, now, code);
    }

    public synchronized void disableInvite(String code) {
        update("UPDATE invite SET status='DISABLED' WHERE code=? AND status='UNUSED'", code);
    }

    public synchronized List<com.examhelper.model.Models.InviteRow> listInvites(int limit,
                                                                               int offset) {
        return query("SELECT * FROM invite ORDER BY created_at DESC LIMIT ? OFFSET ?",
                rs -> new com.examhelper.model.Models.InviteRow(
                        rs.getString("code"), rs.getLong("bonus_tokens"),
                        rs.getString("status"), nullableLong(rs, "expires_at"),
                        rs.getString("created_by"), rs.getString("used_by"),
                        nullableLong(rs, "used_at"), rs.getString("batch_id"),
                        rs.getLong("created_at")), limit, offset);
    }

    public synchronized int countInvites() {
        return query("SELECT COUNT(*) c FROM invite", rs -> rs.getInt("c"))
                .stream().findFirst().orElse(0);
    }

    // ---------------- admin audit ----------------

    public synchronized void insertAdminAudit(String id, String adminUserId, String action,
                                              String targetType, String targetId,
                                              String detailJson, String ipHash, long createdAt) {
        update("""
                INSERT INTO admin_audit(id,admin_user_id,action,target_type,target_id,
                  detail_json,ip_hash,created_at) VALUES(?,?,?,?,?,?,?,?)""",
                id, adminUserId, action, targetType, targetId, detailJson, ipHash, createdAt);
    }

    public synchronized List<com.examhelper.model.Models.AuditRow> listAdminAudits(int limit,
                                                                                   int offset) {
        return query("SELECT * FROM admin_audit ORDER BY created_at DESC LIMIT ? OFFSET ?",
                rs -> new com.examhelper.model.Models.AuditRow(
                        rs.getString("id"), rs.getString("admin_user_id"), rs.getString("action"),
                        rs.getString("target_type"), rs.getString("target_id"),
                        rs.getString("detail_json"), rs.getString("ip_hash"),
                        rs.getLong("created_at")), limit, offset);
    }

    public synchronized int countAdminAudits() {
        return query("SELECT COUNT(*) c FROM admin_audit", rs -> rs.getInt("c"))
                .stream().findFirst().orElse(0);
    }

    // ---------------- usage ----------------

    /** 与 agent_trace 在同一事务内累加的真实/估算用量。 */
    public synchronized void addUsage(String userId, String date, int prompt, int cacheHit,
                                      int completion, boolean estimated) {
        long now = System.currentTimeMillis();
        int used = estimated ? 0 : prompt + completion;
        int est = estimated ? prompt + completion : 0;
        update("""
                INSERT INTO server_daily_usage(usage_date,prompt_tokens,cache_hit_tokens,
                  completion_tokens,used_tokens,calls,updated_at)
                VALUES(?,?,?,?,?,1,?)
                ON CONFLICT(usage_date) DO UPDATE SET
                  prompt_tokens=prompt_tokens+excluded.prompt_tokens,
                  cache_hit_tokens=cache_hit_tokens+excluded.cache_hit_tokens,
                  completion_tokens=completion_tokens+excluded.completion_tokens,
                  used_tokens=used_tokens+excluded.used_tokens,
                  calls=calls+1, updated_at=excluded.updated_at""",
                date, prompt, cacheHit, completion, prompt + completion, now);
        if (userId == null) {
            return;
        }
        update("""
                INSERT INTO user_daily_usage(user_id,usage_date,prompt_tokens,cache_hit_tokens,
                  completion_tokens,used_tokens,estimated_tokens,calls,updated_at)
                VALUES(?,?,?,?,?,?,?,1,?)
                ON CONFLICT(user_id,usage_date) DO UPDATE SET
                  prompt_tokens=prompt_tokens+excluded.prompt_tokens,
                  cache_hit_tokens=cache_hit_tokens+excluded.cache_hit_tokens,
                  completion_tokens=completion_tokens+excluded.completion_tokens,
                  used_tokens=used_tokens+excluded.used_tokens,
                  estimated_tokens=estimated_tokens+excluded.estimated_tokens,
                  calls=calls+1, updated_at=excluded.updated_at""",
                userId, date, prompt, cacheHit, completion, used, est, now);
    }

    public synchronized long serverUsedTokensOn(String date) {
        return query("SELECT COALESCE(used_tokens,0) FROM server_daily_usage WHERE usage_date=?",
                rs -> rs.getLong(1), date).stream().findFirst().orElse(0L);
    }

    public synchronized long usedTokensOn(String userId, String date) {
        return query("""
                SELECT COALESCE(used_tokens,0)+COALESCE(estimated_tokens,0) v
                FROM user_daily_usage WHERE user_id=? AND usage_date=?""",
                rs -> rs.getLong("v"), userId, date).stream().findFirst().orElse(0L);
    }

    public synchronized long actualTokensOn(String userId, String date) {
        return query("""
                SELECT COALESCE(used_tokens,0) v FROM user_daily_usage
                WHERE user_id=? AND usage_date=?""",
                rs -> rs.getLong("v"), userId, date).stream().findFirst().orElse(0L);
    }

    public synchronized long estimatedTokensOn(String userId, String date) {
        return query("""
                SELECT COALESCE(estimated_tokens,0) v FROM user_daily_usage
                WHERE user_id=? AND usage_date=?""",
                rs -> rs.getLong("v"), userId, date).stream().findFirst().orElse(0L);
    }

    public synchronized long totalTokensByUser(String userId) {
        return query("""
                SELECT COALESCE(SUM(prompt_tokens+completion_tokens),0) v
                FROM agent_trace WHERE user_id=?""",
                rs -> rs.getLong("v"), userId).stream().findFirst().orElse(0L);
    }

    /** 只重置额度计数，不删除 agent_trace 历史。 */
    public synchronized void resetDailyUsage(String userId, String date, long now) {
        update("""
                INSERT INTO user_daily_usage(user_id,usage_date,used_tokens,estimated_tokens,
                  reset_at,updated_at) VALUES(?,?,0,0,?,?)
                ON CONFLICT(user_id,usage_date) DO UPDATE SET
                  used_tokens=0, estimated_tokens=0, reset_at=excluded.reset_at,
                  updated_at=excluded.updated_at""", userId, date, now, now);
    }

    // ---------------- helpers ----------------

    private com.examhelper.model.Models.UserRow mapUser(ResultSet rs) throws SQLException {
        return new com.examhelper.model.Models.UserRow(
                rs.getString("id"), rs.getString("username"), rs.getString("display_name"),
                rs.getString("password_hash"), rs.getString("role"), rs.getString("status"),
                rs.getLong("daily_budget_tokens"), rs.getLong("bonus_tokens"),
                rs.getString("invite_code"), rs.getLong("created_at"),
                nullableLong(rs, "last_login_at"), rs.getString("last_login_ip_hash"),
                rs.getInt("failed_login_count"), nullableLong(rs, "locked_until"));
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private DocumentRow mapDoc(ResultSet rs) throws SQLException {
        return new DocumentRow(rs.getString("id"), rs.getString("course_id"),
                rs.getString("rel_path"), rs.getString("ext"), rs.getString("role"),
                rs.getInt("pages"), rs.getInt("raw_chars"), rs.getInt("clean_chars"),
                rs.getInt("low_text_pages"), rs.getString("skip_reason"),
                rs.getString("status"), rs.getInt("est_tokens"),
                rs.getInt("header_footer_lines"), rs.getInt("duplicate_pages"));
    }

    private DocumentRetryRow mapDocumentRetry(ResultSet rs) throws SQLException {
        return new DocumentRetryRow(rs.getString("retry_id"), rs.getString("document_id"),
                rs.getString("request_key"), rs.getString("status"), rs.getString("error"),
                rs.getLong("created_at"), nullableLong(rs, "started_at"),
                nullableLong(rs, "finished_at"));
    }

    private ChunkRow mapChunk(ResultSet rs) throws SQLException {
        return new ChunkRow(rs.getString("id"), rs.getString("document_id"),
                rs.getString("course_id"), rs.getInt("seq"), rs.getInt("loc_start"),
                rs.getInt("loc_end"), rs.getString("loc_kind"), rs.getString("heading_path"),
                rs.getString("text"), rs.getInt("est_tokens"), rs.getString("summary"),
                rs.getString("priority"));
    }

    private TaskRow mapTask(ResultSet rs) throws SQLException {
        return new TaskRow(rs.getString("id"), rs.getString("course_id"), rs.getString("request"),
                rs.getString("status"), rs.getString("error"), rs.getLong("baseline_tokens"),
                rs.getString("output_path"), rs.getLong("created_at"), rs.getLong("finished_at"),
                rs.getString("invite_code"), rs.getString("depth"),
                rs.getInt("need_practice") != 0, rs.getString("scope_json"),
                rs.getInt("tokens_used"), rs.getString("stop_reason"), rs.getString("error_code"));
    }

    private TraceRow mapTrace(ResultSet rs) throws SQLException {
        return new TraceRow(rs.getString("task_id"), rs.getString("user_id"),
                rs.getString("agent"), rs.getString("model"),
                rs.getInt("prompt_tokens"), rs.getInt("cache_hit_tokens"),
                rs.getInt("completion_tokens"), rs.getLong("latency_ms"),
                rs.getString("chapter"), rs.getInt("success") != 0,
                rs.getString("error_code"), rs.getString("request_id"));
    }

    private ImportJobRow mapImportJob(ResultSet rs) throws SQLException {
        return new ImportJobRow(rs.getString("id"), rs.getString("course_id"),
                rs.getString("phase"), rs.getString("status"), rs.getInt("total"),
                rs.getInt("done"), rs.getInt("failed"), rs.getLong("started_at"),
                rs.getLong("finished_at"), rs.getString("error"));
    }

    private UploadSessionRow mapUploadSession(ResultSet rs) throws SQLException {
        return new UploadSessionRow(rs.getString("upload_id"), rs.getString("course_id"),
                rs.getString("owner_id"), rs.getString("client_token"), rs.getString("file_name"),
                rs.getLong("file_size"), nullableLong(rs, "last_modified"),
                rs.getInt("chunk_size"), rs.getInt("total_chunks"),
                rs.getInt("received_chunks"), rs.getString("status"),
                rs.getString("archive_sha256"), rs.getString("import_job_id"),
                rs.getString("error"), rs.getLong("created_at"), rs.getLong("updated_at"),
                rs.getLong("expires_at"), nullableLong(rs, "completed_at"));
    }

    private UploadChunkRow mapUploadChunk(ResultSet rs) throws SQLException {
        return new UploadChunkRow(rs.getString("upload_id"), rs.getInt("chunk_index"),
                rs.getLong("size"), rs.getString("sha256"), rs.getString("storage_key"),
                rs.getLong("confirmed_at"));
    }

    private com.examhelper.model.Models.IndexJobRow mapIndexJob(ResultSet rs)
            throws SQLException {
        return new com.examhelper.model.Models.IndexJobRow(
                rs.getString("job_id"), rs.getString("course_id"), rs.getString("owner_id"),
                rs.getInt("is_current") != 0, rs.getString("current_run_id"),
                rs.getString("status"), rs.getString("phase"), rs.getInt("total_chunks"),
                rs.getInt("processed_chunks"), rs.getInt("total_files"),
                rs.getInt("processed_files"), rs.getInt("failed_files"),
                rs.getString("current_files_json"), rs.getInt("current_file_overflow"),
                rs.getInt("batch_index"), rs.getInt("batch_count"), rs.getInt("map_version"),
                rs.getInt("map_complete") != 0, rs.getString("mode"), rs.getInt("token_budget"),
                rs.getInt("tokens_used"), rs.getString("stop_reason"),
                rs.getString("last_error"), rs.getLong("snapshot_revision"),
                nullableLong(rs, "snapshot_saved_at"), rs.getLong("created_at"),
                rs.getLong("updated_at"), nullableLong(rs, "finished_at"));
    }

    private com.examhelper.model.Models.IndexRunRow mapIndexRun(ResultSet rs)
            throws SQLException {
        return new com.examhelper.model.Models.IndexRunRow(
                rs.getString("run_id"), rs.getString("job_id"), rs.getInt("run_seq"),
                rs.getString("resumed_from_run_id"), rs.getString("status"),
                rs.getString("phase"), rs.getInt("start_processed"), rs.getInt("run_processed"),
                rs.getInt("failed_batches"), rs.getInt("prompt_tokens"),
                rs.getInt("completion_tokens"), rs.getLong("started_at"),
                nullableLong(rs, "finished_at"), rs.getInt("stop_requested") != 0,
                rs.getString("pending_stop_reason"), nullableLong(rs, "pending_stop_at"),
                rs.getString("stop_reason"), rs.getString("last_error"));
    }

    public synchronized <T> List<T> querySql(String sql, SqlMapper<T> mapper, Object... args) {
        return query(sql, mapper::map, args);
    }

    public synchronized int updateSql(String sql, Object... args) {
        return updateCount(sql, args);
    }

    public synchronized long countSql(String sql, Object... args) {
        return query(sql, rs -> rs.getLong(1), args).stream().findFirst().orElse(0L);
    }

    private void update(String sql, Object... args) {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            bind(ps, args);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("SQL 执行失败: " + sql, e);
        }
    }

    private int updateCount(String sql, Object... args) {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            bind(ps, args);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("SQL 执行失败: " + sql, e);
        }
    }

    private <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                List<T> list = new ArrayList<>();
                while (rs.next()) {
                    list.add(mapper.map(rs));
                }
                return list;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("SQL 查询失败: " + sql, e);
        }
    }

    private void bind(PreparedStatement ps, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            ps.setObject(i + 1, args[i]);
        }
    }

    @FunctionalInterface
    public interface SqlMapper<T> {
        T map(ResultSet rs) throws SQLException;
    }

    @FunctionalInterface
    private interface RowMapper<T> {
        T map(ResultSet rs) throws SQLException;
    }
}
