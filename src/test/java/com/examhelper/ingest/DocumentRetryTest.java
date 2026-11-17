package com.examhelper.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.examhelper.index.ChunkIndexer;
import com.examhelper.index.IndexRecoveryService;
import com.examhelper.model.DomainEnums.DocumentRetryStatus;
import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.DocumentRetryRow;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.DocumentStorageInfo;
import com.examhelper.model.Models.SectionRow;
import com.examhelper.model.Models.TaskRow;
import com.examhelper.support.TestIndexFixture;
import com.examhelper.util.Json;
import com.examhelper.web.ApiException;
import com.examhelper.web.dto.DocumentRetryResponse;
import com.examhelper.web.dto.DocumentView;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

/** 7.2/7.4：三路径、幂等、单文档原子替换、增量索引与课程删除/对账。 */
class DocumentRetryTest extends UploadTestSupport {

    private static final byte[] BROKEN_BYTES = new byte[]{9, 8, 7, 6, 5, 4, 3, 2, 1};

    @Autowired
    DocumentRetryService retries;

    @Autowired
    ChunkIndexer chunkIndexer;

    @Autowired
    IndexRecoveryService recovery;

    @Test
    void retrySuccessReplacesOnlyTargetDocument() throws Exception {
        String cookie = newUserCookie("ro");
        String courseId = createCourse(cookie, "重试成功-" + System.nanoTime());
        byte[] goodA = docx("第一章 稳定内容", "定义：这是不应被重试改写的稳定知识点。");
        byte[] goodB = docx("第二章 稳定内容", "定理：另一个不应被重试改写的知识点。");
        Map<String, DocumentRow> docs = importZip(cookie, courseId, linked(
                "课件/正常A.docx", goodA,
                "课件/损坏.docx", BROKEN_BYTES,
                "课件/正常B.docx", goodB));
        DocumentRow broken = docs.get("课件/损坏.docx");
        DocumentRow normalA = docs.get("课件/正常A.docx");
        DocumentRow normalB = docs.get("课件/正常B.docx");
        List<String> chunksA = chunkIds(normalA.id());
        List<String> chunksB = chunkIds(normalB.id());
        String statusA = normalA.status();
        String reasonA = normalA.skipReason();
        String statusB = normalB.status();
        String reasonB = normalB.skipReason();
        assertTrue(chunksA.size() > 0);
        assertTrue(chunksB.size() > 0);

        chunkIndexer.index(courseId);
        Set<String> indexedBefore = db.indexedChunkIds(courseId);
        assertTrue(indexedBefore.containsAll(chunksA));
        assertTrue(indexedBefore.containsAll(chunksB));

        Path source = sourcePath(broken);
        Files.write(source, docx("重试后的新章节",
                "定义：重试成功后的新知识点保留原出处规则。",
                "定理：只替换目标文档，其他文档保持不变。"));

        String key = "key-ok-" + System.nanoTime();
        DocumentRetryResponse accepted = retries.retry(courseId, broken.id(), key);
        assertFalse(accepted.duplicate());
        assertEquals(DocumentRetryStatus.RETRYING, accepted.status());
        assertEquals(1, accepted.document().retryCount());
        assertEquals("PROCESSING", accepted.document().status());
        assertFalse(accepted.document().retryable(), "重试中不可再次重试");

        DocumentRetryRow done = awaitRetry(broken.id());
        assertEquals("OK", done.status());

        DocumentRow reloaded = db.getDocument(broken.id());
        assertEquals("OK", reloaded.status());
        assertEquals(1, storageInfo(broken.id()).retryCount());
        assertNull(storageInfo(broken.id()).retrySourceKey(), "成功后应清空内部来源键");
        assertFalse(Files.exists(source), "成功后应删除来源文件");
        List<ChunkRow> newChunks = db.chunksOfDocument(broken.id());
        assertTrue(newChunks.size() > 0, "重试成功应写入新片段");
        assertTrue(db.indexedChunkIds(courseId).containsAll(chunksA), "其他文档索引不变");
        assertTrue(db.indexedChunkIds(courseId).containsAll(chunksB), "其他文档索引不变");
        for (ChunkRow chunk : newChunks) {
            assertEquals(1, queryLong("SELECT COUNT(*) FROM chunk_fts WHERE chunk_id=?", chunk.id()),
                    "新片段应有 FTS 行");
        }
        assertEquals(chunksA, chunkIds(normalA.id()), "其他文档 chunk id 不变");
        assertEquals(chunksB, chunkIds(normalB.id()), "其他文档 chunk id 不变");
        assertEquals(statusA, db.getDocument(normalA.id()).status());
        assertEquals(reasonA, db.getDocument(normalA.id()).skipReason());
        assertEquals(statusB, db.getDocument(normalB.id()).status());
        assertEquals(reasonB, db.getDocument(normalB.id()).skipReason());
        assertEquals(1, queryLong("SELECT COUNT(*) FROM document WHERE course_id=? AND rel_path=?",
                courseId, "课件/损坏.docx"), "重试不得新增同路径重复文档");

        DocumentView view = retries.view(broken.id());
        assertFalse(view.retryable());
        assertEquals(DocumentRetryStatus.OK, view.retryStatus());
        assertEquals(1, view.retryCount());
        assertNull(view.retryHint());
    }

    @Test
    void sameIdempotencyKeyProcessesOnlyOnce() throws Exception {
        String cookie = newUserCookie("ri");
        String courseId = createCourse(cookie, "重试幂等-" + System.nanoTime());
        DocumentRow broken = importError(cookie, courseId);
        Files.write(sourcePath(broken), docx("幂等章节", "定义：同一个请求键只应处理一次。"));
        String key = "key-idem-" + System.nanoTime();

        DocumentRetryResponse first = retries.retry(courseId, broken.id(), key);
        assertFalse(first.duplicate());
        DocumentRetryResponse second = retries.retry(courseId, broken.id(), key);
        assertTrue(second.duplicate(), "同 key 网络重试应返回同一次结果");
        assertEquals(1, second.document().retryCount(), "重复 key 不增加 retryCount");
        assertEquals(1, db.countDocumentRetries(broken.id()), "同 key 只有一条重试记录");

        awaitRetry(broken.id());
        DocumentRetryResponse third = retries.retry(courseId, broken.id(), key);
        assertTrue(third.duplicate());
        assertEquals(1, third.document().retryCount());
        assertEquals(1, db.countDocumentRetries(broken.id()));
    }

    @Test
    void resendingSameIdempotencyKeyOverHttpKeepsSingleBusinessFact() throws Exception {
        String cookie = newUserCookie("rhttp");
        String courseId = createCourse(cookie, "重试网络幂等-" + System.nanoTime());
        DocumentRow broken = importError(cookie, courseId);
        Files.write(sourcePath(broken), docx("网络重试章节",
                "定义：同一个 Idempotency-Key 的网络重发只应产生一次业务事实。"));
        String key = "key-http-" + System.nanoTime();

        MvcResult firstResult = mvc.perform(post(
                        "/api/courses/{c}/documents/{d}/retry", courseId, broken.id())
                        .cookie(cookieOf(cookie))
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andReturn();
        assertEquals(200, firstResult.getResponse().getStatus());
        JsonNode first = Json.MAPPER.readTree(firstResult.getResponse()
                .getContentAsString(StandardCharsets.UTF_8));
        assertFalse(first.path("duplicate").asBoolean());
        String retryId = first.path("retryId").asText();
        assertTrue(retryId.length() > 0);

        MvcResult resentResult = mvc.perform(post(
                        "/api/courses/{c}/documents/{d}/retry", courseId, broken.id())
                        .cookie(cookieOf(cookie))
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andReturn();
        assertEquals(200, resentResult.getResponse().getStatus());
        JsonNode resent = Json.MAPPER.readTree(resentResult.getResponse()
                .getContentAsString(StandardCharsets.UTF_8));
        assertTrue(resent.path("duplicate").asBoolean(), "同一请求键必须返回同一次处理结果");
        assertEquals(retryId, resent.path("retryId").asText(), "重复请求不得创建新重试事实");
        assertEquals(1, queryLong("SELECT COUNT(*) FROM document_retry WHERE document_id=?",
                broken.id()), "数据库只能有一条重试记录");

        assertEquals("OK", awaitRetry(broken.id()).status());
        assertEquals(1, queryLong("SELECT COUNT(*) FROM document_retry WHERE document_id=?",
                broken.id()), "异步完成后仍只能有一条重试记录");
    }

    @Test
    void retryLowTextClearsSourceAndDisablesErrorRetry() throws Exception {
        String cookie = newUserCookie("rl");
        String courseId = createCourse(cookie, "重试低文本-" + System.nanoTime());
        DocumentRow broken = importError(cookie, courseId);
        Path source = sourcePath(broken);
        Files.write(source, docx());

        retries.retry(courseId, broken.id(), "key-low-" + System.nanoTime());
        DocumentRetryRow done = awaitRetry(broken.id());
        assertEquals("LOW_TEXT", done.status());

        DocumentRow reloaded = db.getDocument(broken.id());
        assertEquals("LOW_TEXT", reloaded.status());
        assertTrue(reloaded.skipReason().contains("OCR"));
        DocumentStorageInfo info = storageInfo(broken.id());
        assertNull(info.retrySourceKey(), "低文本成功后应清空来源键");
        assertFalse(Files.exists(source));
        DocumentView view = retries.view(broken.id());
        assertFalse(view.retryable(), "LOW_TEXT 不是 ERROR，不再提供重试");
        assertNull(view.retryHint());
        assertEquals(DocumentRetryStatus.LOW_TEXT, view.retryStatus());

        ApiException e = assertThrows(ApiException.class,
                () -> retries.retry(courseId, broken.id(), "key-low-next-" + System.nanoTime()));
        assertEquals(409, e.status());
        assertEquals("DOCUMENT_NOT_RETRYABLE", e.code());
    }

    @Test
    void retryStillErrorKeepsSourceAndCountsEveryActiveAttempt() throws Exception {
        String cookie = newUserCookie("re");
        String courseId = createCourse(cookie, "重试仍失败-" + System.nanoTime());
        DocumentRow broken = importError(cookie, courseId);

        retries.retry(courseId, broken.id(), "key-err-1-" + System.nanoTime());
        DocumentRetryRow first = awaitRetry(broken.id());
        assertEquals("ERROR", first.status());
        assertTrue(first.error().startsWith("解析失败"));

        DocumentRow reloaded = db.getDocument(broken.id());
        assertEquals("ERROR", reloaded.status());
        assertTrue(reloaded.skipReason().startsWith("解析失败:"));
        DocumentStorageInfo info = storageInfo(broken.id());
        assertNotNull(info.retrySourceKey(), "仍失败必须保留来源");
        assertEquals(1, info.retryCount());
        assertTrue(Files.isRegularFile(sourcePath(broken)));
        DocumentView view = retries.view(broken.id());
        assertTrue(view.retryable(), "仍失败且来源存在时应允许再次重试");
        assertEquals(DocumentRetryStatus.ERROR, view.retryStatus());
        assertNotNull(view.lastRetryError());

        retries.retry(courseId, broken.id(), "key-err-2-" + System.nanoTime());
        awaitRetry(broken.id());
        assertEquals(2, storageInfo(broken.id()).retryCount(), "新主动重试应增加计数");
        assertEquals(2, db.countDocumentRetries(broken.id()));
        assertEquals("ERROR", db.getDocument(broken.id()).status());
    }

    @Test
    void retryTransactionRollsBackWithoutHalfChunks() throws Exception {
        String cookie = newUserCookie("rr");
        String courseId = createCourse(cookie, "重试原子性-" + System.nanoTime());
        DocumentRow broken = importError(cookie, courseId);
        Files.write(sourcePath(broken), docx("原子性章节", "定义：事务失败不得留下半批片段。"));

        String old1 = "old-" + broken.id() + "-1";
        String old2 = "old-" + broken.id() + "-2";
        db.insertChunk(new ChunkRow(old1, broken.id(), courseId, 0, 1, 1, "PARAGRAPH",
                "旧章节", "旧片段的稳定内容用于验证回滚。", 10, "旧摘要", "了解"));
        db.insertChunk(new ChunkRow(old2, broken.id(), courseId, 1, 2, 2, "PARAGRAPH",
                "旧章节", "第二个旧片段也必须完整保留。", 10, "旧摘要", "了解"));
        db.upsertChunkIndex(old1, "旧摘要", "旧知识点", "了解", "RULE");
        db.upsertChunkIndex(old2, "旧摘要", "旧知识点", "了解", "RULE");
        executeSql("CREATE TRIGGER fail_retry_chunk_" + broken.id()
                + " BEFORE INSERT ON chunk WHEN NEW.document_id='" + broken.id()
                + "' BEGIN SELECT RAISE(ABORT,'retry boom'); END");

        retries.retry(courseId, broken.id(), "key-rollback-" + System.nanoTime());
        DocumentRetryRow done = awaitRetry(broken.id());
        assertEquals("ERROR", done.status());

        List<String> after = chunkIds(broken.id());
        assertEquals(List.of(old1, old2), after, "失败事务必须回滚，旧片段完整保留");
        assertEquals(1, queryLong("SELECT COUNT(*) FROM chunk_index WHERE chunk_id=?", old1));
        assertEquals(1, queryLong("SELECT COUNT(*) FROM chunk_index WHERE chunk_id=?", old2));
        assertEquals("ERROR", db.getDocument(broken.id()).status());
        assertTrue(Files.isRegularFile(sourcePath(broken)), "事务失败保留来源");
    }

    @Test
    void retryThenIndexOnlyProcessesChangedChunks() throws Exception {
        String cookie = newUserCookie("rx");
        String courseId = createCourse(cookie, "重试增量索引-" + System.nanoTime());
        Map<String, DocumentRow> docs = importZip(cookie, courseId, linked(
                "课件/正常A.docx", docx("第一章 稳定内容", "定义：既有索引不应被重复处理。"),
                "课件/损坏.docx", BROKEN_BYTES,
                "课件/正常B.docx", docx("第二章 稳定内容", "定理：既有索引保持原样。")));
        DocumentRow broken = docs.get("课件/损坏.docx");
        DocumentRow normalA = docs.get("课件/正常A.docx");
        DocumentRow normalB = docs.get("课件/正常B.docx");
        List<String> chunksA = chunkIds(normalA.id());
        List<String> chunksB = chunkIds(normalB.id());

        chunkIndexer.index(courseId);
        Set<String> before = db.indexedChunkIds(courseId);
        assertTrue(before.containsAll(chunksA));
        assertTrue(before.containsAll(chunksB));
        executeSql("UPDATE chunk_index SET indexed_at=111 WHERE chunk_id IN "
                + "(SELECT id FROM chunk WHERE course_id='" + courseId + "')");

        Files.write(sourcePath(broken), docx("新增章节",
                "定义：重试后新增的片段需要被下一次索引处理。",
                "定理：既有片段不应重复索引。"));
        retries.retry(courseId, broken.id(), "key-index-" + System.nanoTime());
        DocumentRetryRow done = awaitRetry(broken.id());
        assertEquals("OK", done.status());
        List<String> newChunks = chunkIds(broken.id());
        assertTrue(newChunks.size() > 0);
        for (String chunkId : newChunks) {
            assertFalse(before.contains(chunkId), "新片段在重试前不应已索引");
        }

        chunkIndexer.index(courseId);
        Set<String> after = db.indexedChunkIds(courseId);
        assertTrue(after.containsAll(before), "既有索引不丢失");
        assertTrue(after.containsAll(newChunks), "新片段应被增量索引");
        assertEquals(before.size(), queryLong(
                        "SELECT COUNT(*) FROM chunk_index ci JOIN chunk c ON c.id=ci.chunk_id "
                                + "WHERE c.course_id=? AND ci.indexed_at=111", courseId),
                "既有索引的 indexed_at 不应被重写");
        assertEquals(newChunks.size(), queryLong(
                "SELECT COUNT(*) FROM chunk_index ci JOIN chunk c ON c.id=ci.chunk_id "
                        + "WHERE c.document_id=? AND ci.indexed_at>111", broken.id()));
        assertEquals(chunksA, chunkIds(normalA.id()));
        assertEquals(chunksB, chunkIds(normalB.id()));
    }

    @Test
    void retryDoesNotRewriteExistingTaskOrGuide() throws Exception {
        String cookie = newUserCookie("rh");
        String courseId = createCourse(cookie, "重试历史产物-" + System.nanoTime());
        Map<String, DocumentRow> docs = importZip(cookie, courseId, linked(
                "课件/正常.docx", docx("第一章 概率基础",
                        "定义：概率是随机事件发生可能性的度量。",
                        "定理：互斥事件满足 P(A∪B)=P(A)+P(B)。"),
                "课件/损坏.docx", BROKEN_BYTES));
        DocumentRow broken = docs.get("课件/损坏.docx");
        TaskSnapshot snapshot = generateTask(cookie, courseId);

        Files.write(sourcePath(broken), docx("重试新增章节",
                "定义：重试新增材料不应自动改写已生成指南。"));
        retries.retry(courseId, broken.id(), "key-history-" + System.nanoTime());
        assertEquals("OK", awaitRetry(broken.id()).status());

        assertEquals(snapshot.task(), db.getTask(snapshot.taskId()));
        assertEquals(snapshot.sections(), db.listSections(snapshot.taskId()));
        assertEquals(snapshot.guide(), guideBody(cookie, snapshot.taskId()));
    }

    @Test
    void courseDeleteCleansRetryRecordsAndSources() throws Exception {
        String cookie = newUserCookie("rd");
        String courseId = createCourse(cookie, "重试删除-" + System.nanoTime());
        DocumentRow broken = importError(cookie, courseId);
        Path source = sourcePath(broken);
        retries.retry(courseId, broken.id(), "key-delete-" + System.nanoTime());
        assertEquals("ERROR", awaitRetry(broken.id()).status());
        assertTrue(Files.isRegularFile(source));
        assertEquals(1, queryLong("SELECT COUNT(*) FROM document_retry WHERE document_id=?",
                broken.id()));

        MvcResult deleted = mvc.perform(delete("/api/courses/{c}", courseId)
                        .cookie(cookieOf(cookie)))
                .andReturn();
        assertEquals(200, deleted.getResponse().getStatus());
        assertNull(db.getCourse(courseId));
        assertEquals(0, queryLong("SELECT COUNT(*) FROM document_retry WHERE document_id=?",
                broken.id()));
        assertEquals(0, queryLong("SELECT COUNT(*) FROM document WHERE id=?", broken.id()));
        assertFalse(Files.exists(source), "课程删除后来源文件应被清理");
    }

    @Test
    void residualSourcesAreReconciledAtStartup() throws Exception {
        String cookie = newUserCookie("rc");
        String courseId = createCourse(cookie, "重试对账-" + System.nanoTime());
        DocumentRow broken = importError(cookie, courseId);
        Path referenced = sourcePath(broken);
        Path stray = dataDir().resolve("import-sources").resolve("cccccccccccc")
                .resolve("dddddddddddd");
        Files.createDirectories(stray.getParent());
        Files.write(stray, new byte[]{1, 2, 3, 4});

        recovery.recover();

        assertTrue(Files.isRegularFile(referenced), "数据库仍引用的来源不得删除");
        assertFalse(Files.exists(stray), "无引用的残留来源应由对账清理");
        assertEquals("ERROR", db.getDocument(broken.id()).status(), "对账不替代文档结果");
    }

    // ---------------- 辅助 ----------------

    private DocumentRow importError(String cookie, String courseId) throws Exception {
        Map<String, DocumentRow> docs = importZip(cookie, courseId, linked(
                "课件/正常.docx", docx("正常章节", "定义：用于对照的稳定知识点。"),
                "课件/损坏.docx", BROKEN_BYTES));
        DocumentRow broken = docs.get("课件/损坏.docx");
        assertNotNull(broken);
        assertEquals("ERROR", broken.status());
        return broken;
    }

    private Map<String, DocumentRow> importZip(String cookie, String courseId,
                                               Map<String, byte[]> entries) throws Exception {
        JsonNodeResult uploaded = uploadLiteralZip(cookie, courseId, "materials.zip", zip(entries));
        assertEquals(200, uploaded.status(), uploaded.body());
        awaitImportDone(cookie, courseId);
        Map<String, DocumentRow> map = new LinkedHashMap<>();
        for (DocumentRow doc : db.listDocuments(courseId)) {
            map.put(doc.relPath(), doc);
        }
        return map;
    }

    private static Map<String, byte[]> linked(Object... pairs) {
        Map<String, byte[]> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put((String) pairs[i], (byte[]) pairs[i + 1]);
        }
        return map;
    }

    private List<String> chunkIds(String documentId) {
        List<String> ids = new ArrayList<>();
        for (ChunkRow chunk : db.chunksOfDocument(documentId)) {
            ids.add(chunk.id());
        }
        return ids;
    }

    private DocumentStorageInfo storageInfo(String documentId) {
        DocumentStorageInfo info = db.documentStorageInfo(documentId);
        assertNotNull(info);
        return info;
    }

    private Path sourcePath(DocumentRow doc) {
        DocumentStorageInfo info = storageInfo(doc.id());
        assertNotNull(info.retrySourceKey());
        return dataDir().resolve(info.retrySourceKey());
    }

    private DocumentRetryRow awaitRetry(String documentId) throws Exception {
        long deadline = System.currentTimeMillis() + 30_000;
        DocumentRetryRow last = null;
        while (System.currentTimeMillis() < deadline) {
            last = db.latestDocumentRetry(documentId);
            if (last != null && !"RETRYING".equals(last.status())) {
                return last;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("等待重试终态超时，最后状态: "
                + (last == null ? "null" : last.status()));
    }

    private TaskSnapshot generateTask(String cookie, String courseId) throws Exception {
        TestIndexFixture.markDone(db, courseId);
        MvcResult created = mvc.perform(post("/api/courses/{c}/tasks", courseId)
                        .cookie(cookieOf(cookie))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"request\":\"整理必考点\"}"))
                .andReturn();
        assertEquals(200, created.getResponse().getStatus());
        String taskId = Json.MAPPER.readTree(created.getResponse()
                .getContentAsString(StandardCharsets.UTF_8)).path("id").asText();
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            JsonNode node = Json.MAPPER.readTree(taskBody(cookie, taskId));
            String status = node.path("task").path("status").asText();
            if ("DONE".equals(status)) {
                TaskRow task = db.getTask(taskId);
                List<SectionRow> sections = db.listSections(taskId);
                return new TaskSnapshot(taskId, task, sections, guideBody(cookie, taskId));
            }
            assertEquals(false, "FAILED".equals(status), "生成任务失败: " + node);
            Thread.sleep(100);
        }
        throw new AssertionError("等待生成任务完成超时");
    }

    private String taskBody(String cookie, String taskId) throws Exception {
        MvcResult result = mvc.perform(get("/api/tasks/{id}", taskId)
                        .cookie(cookieOf(cookie)))
                .andReturn();
        assertEquals(200, result.getResponse().getStatus());
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private String guideBody(String cookie, String taskId) throws Exception {
        MvcResult result = mvc.perform(get("/api/tasks/{id}/guide", taskId)
                        .cookie(cookieOf(cookie)))
                .andReturn();
        assertEquals(200, result.getResponse().getStatus());
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private record TaskSnapshot(String taskId, TaskRow task, List<SectionRow> sections,
                                String guide) {
    }
}