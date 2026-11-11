package com.examhelper.store;

import com.examhelper.config.ExamHelperProperties;
import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.Course;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.ImportJobRow;
import com.examhelper.model.Models.KnowledgeMapRow;
import com.examhelper.model.Models.SectionRow;
import com.examhelper.model.Models.TaskEventRow;
import com.examhelper.model.Models.TaskRow;
import com.examhelper.model.Models.TokenTotal;
import com.examhelper.model.Models.TraceRow;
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
        update("INSERT INTO course(id,name,type,created_at) VALUES(?,?,?,?)",
                c.id(), c.name(), c.type(), c.createdAt());
    }

    public synchronized List<Course> listCourses() {
        return query("SELECT * FROM course ORDER BY created_at DESC", rs -> new Course(
                rs.getString("id"), rs.getString("name"), rs.getString("type"),
                rs.getLong("created_at")));
    }

    public synchronized Course getCourse(String id) {
        List<Course> list = query("SELECT * FROM course WHERE id=?", rs -> new Course(
                rs.getString("id"), rs.getString("name"), rs.getString("type"),
                rs.getLong("created_at")), id);
        return list.isEmpty() ? null : list.get(0);
    }

    public synchronized void deleteCourse(String id) {
        inTransaction(() -> {
            update("DELETE FROM chunk_fts WHERE course_id=?", id);
            update("DELETE FROM chunk_index WHERE chunk_id IN (SELECT id FROM chunk WHERE course_id=?)", id);
            update("DELETE FROM chunk WHERE course_id=?", id);
            update("DELETE FROM document WHERE course_id=?", id);
            update("DELETE FROM section WHERE task_id IN (SELECT id FROM task WHERE course_id=?)", id);
            update("DELETE FROM section_memory WHERE task_id IN (SELECT id FROM task WHERE course_id=?)", id);
            update("DELETE FROM review_finding WHERE task_id IN (SELECT id FROM task WHERE course_id=?)", id);
            update("DELETE FROM task_event WHERE task_id IN (SELECT id FROM task WHERE course_id=?)", id);
            update("DELETE FROM agent_trace WHERE task_id IN (SELECT id FROM task WHERE course_id=?)", id);
            update("DELETE FROM task WHERE course_id=?", id);
            update("DELETE FROM knowledge_map WHERE course_id=?", id);
            update("DELETE FROM exam_blueprint WHERE course_id=?", id);
            update("DELETE FROM baseline WHERE course_id=?", id);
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
        update("""
                INSERT INTO task(id,course_id,request,status,error,baseline_tokens,output_path,
                  created_at,finished_at,invite_code,depth,need_practice,scope_json,tokens_used)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                t.id(), t.courseId(), t.request(), t.status(), t.error(), t.baselineTokens(),
                t.outputPath(), t.createdAt(), t.finishedAt(), t.inviteCode(), t.depth(),
                t.needPractice() ? 1 : 0, t.scopeJson(), t.tokensUsed());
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

    public synchronized void setTaskOutput(String id, String path) {
        update("UPDATE task SET output_path=? WHERE id=?", path, id);
    }

    public synchronized void setTaskPlan(String id, String planJson) {
        update("UPDATE task SET plan_json=? WHERE id=?", planJson, id);
    }

    public synchronized String getTaskPlan(String id) {
        return query("SELECT plan_json FROM task WHERE id=?", rs -> rs.getString("plan_json"), id)
                .stream().findFirst().orElse(null);
    }

    public synchronized void setTaskScope(String id, String scopeJson, String depth,
                                          boolean needPractice) {
        update("UPDATE task SET scope_json=?,depth=?,need_practice=? WHERE id=?",
                scopeJson, depth, needPractice ? 1 : 0, id);
    }

    public synchronized void setTaskTokensUsed(String id, int tokens) {
        update("UPDATE task SET tokens_used=? WHERE id=?", tokens, id);
    }

    public synchronized TaskRow getTask(String id) {
        List<TaskRow> list = query("SELECT * FROM task WHERE id=?", this::mapTask, id);
        return list.isEmpty() ? null : list.get(0);
    }

    public synchronized List<TaskRow> listTasks(String courseId) {
        return query("SELECT * FROM task WHERE course_id=? ORDER BY created_at DESC", this::mapTask, courseId);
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

    // ---------------- trace ----------------

    public synchronized void insertTrace(TraceRow t) {
        update("""
                INSERT INTO agent_trace(task_id,agent,model,prompt_tokens,cache_hit_tokens,
                  completion_tokens,latency_ms,created_at,chapter,success,error_code,request_id)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?)""",
                t.taskId(), t.agent(), t.model(), t.promptTokens(), t.cacheHitTokens(),
                t.completionTokens(), t.latencyMs(), System.currentTimeMillis(),
                t.chapter(), t.success() ? 1 : 0, t.errorCode(), t.requestId());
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

    // ---------------- helpers ----------------

    private DocumentRow mapDoc(ResultSet rs) throws SQLException {
        return new DocumentRow(rs.getString("id"), rs.getString("course_id"),
                rs.getString("rel_path"), rs.getString("ext"), rs.getString("role"),
                rs.getInt("pages"), rs.getInt("raw_chars"), rs.getInt("clean_chars"),
                rs.getInt("low_text_pages"), rs.getString("skip_reason"),
                rs.getString("status"), rs.getInt("est_tokens"),
                rs.getInt("header_footer_lines"), rs.getInt("duplicate_pages"));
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
                rs.getInt("tokens_used"));
    }

    private TraceRow mapTrace(ResultSet rs) throws SQLException {
        return new TraceRow(rs.getString("task_id"), rs.getString("agent"), rs.getString("model"),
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

    private void update(String sql, Object... args) {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            bind(ps, args);
            ps.executeUpdate();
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
    private interface RowMapper<T> {
        T map(ResultSet rs) throws SQLException;
    }
}