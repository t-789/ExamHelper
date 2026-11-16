package com.examhelper.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.examhelper.index.IndexRecoveryService;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.DocumentStorageInfo;
import com.examhelper.util.Json;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** 7.3：重试接口的所有者边界、错误映射、互斥与启动恢复。 */
class DocumentRetryApiTest extends UploadTestSupport {

    private static final byte[] BROKEN_BYTES = new byte[]{9, 8, 7, 6, 5, 4, 3, 2, 1};

    @Autowired
    IndexRecoveryService recovery;

    @Test
    void retryIsOwnerOnlyAndNeverLeaksInternalState() throws Exception {
        String owner = newUserCookie("ao");
        String stranger = newUserCookie("as");
        String admin = login("admin", "AdminPass123");
        String courseId = createCourse(owner, "重试越权-" + System.nanoTime());
        DocumentRow broken = importError(owner, courseId);
        Path source = sourcePath(broken);

        JsonNodeResult strangerRetry = retryPost(stranger, courseId, broken.id(), "key-x-" + System.nanoTime());
        assertEquals(404, strangerRetry.status());
        assertEquals("NOT_FOUND", strangerRetry.text("code"));
        assertFalse(strangerRetry.body().contains("retrySourceKey"));
        assertFalse(strangerRetry.body().contains("import-sources"));
        assertUnchanged(broken.id(), "ERROR");
        assertTrue(Files.isRegularFile(source));

        JsonNodeResult adminRetry = retryPost(admin, courseId, broken.id(), "key-a-" + System.nanoTime());
        assertEquals(404, adminRetry.status(), "管理员不豁免课程所有者校验");

        JsonNodeResult strangerGet = getDocument(stranger, courseId, broken.id());
        assertEquals(404, strangerGet.status());
        assertFalse(strangerGet.body().contains("retryable"));

        JsonNodeResult ownerGet = getDocument(owner, courseId, broken.id());
        assertEquals(200, ownerGet.status(), ownerGet.body());
        JsonNode view = ownerGet.json();
        assertEquals("ERROR", view.path("status").asText());
        assertTrue(view.path("retryable").asBoolean());
        assertTrue(view.path("retryStatus").isNull());
        assertEquals(0, view.path("retryCount").asInt());
        assertTrue(view.path("retryHint").isNull());
        assertFalse(ownerGet.body().contains("retrySourceKey"));
        assertFalse(ownerGet.body().contains("importJobId"));
        assertFalse(ownerGet.body().contains("import-sources"));
    }

    @Test
    void retryErrorMappingFollowsDocumentStateAndSourcePresence() throws Exception {
        String cookie = newUserCookie("ae");
        String courseId = createCourse(cookie, "重试错误映射-" + System.nanoTime());
        Map<String, DocumentRow> docs = importZip(cookie, courseId);
        DocumentRow broken = docs.get("课件/损坏.docx");
        DocumentRow normal = docs.get("课件/正常.docx");

        JsonNodeResult noKey = retryPost(cookie, courseId, broken.id(), null);
        assertEquals(400, noKey.status());
        assertEquals("INVALID_IDEMPOTENCY_KEY", noKey.text("code"));

        JsonNodeResult notError = retryPost(cookie, courseId, normal.id(), "key-n-" + System.nanoTime());
        assertEquals(409, notError.status());
        assertEquals("DOCUMENT_NOT_RETRYABLE", notError.text("code"));

        String missingId = Json.id();
        String missingKey = "import-sources/" + Json.id() + "/" + Json.id();
        Files.deleteIfExists(dataDir().resolve(missingKey));
        db.insertDocument(new DocumentRow(missingId, courseId, "课件/来源缺失.docx", "docx",
                "LECTURE", 0, 0, 0, 0, "解析失败", "ERROR", 0, 0, 0), "err-missing");
        db.updateDocumentImportSource(missingId, null, missingKey);
        JsonNodeResult missing = retryPost(cookie, courseId, missingId, "key-m-" + System.nanoTime());
        assertEquals(409, missing.status());
        assertEquals("RETRY_SOURCE_MISSING", missing.text("code"));
        assertEquals(0, queryLong("SELECT COUNT(*) FROM document_retry WHERE document_id=?", missingId));
        assertEquals(0, storageInfo(missingId).retryCount());
    }

    @Test
    void indexRunningBlocksRetryAndActiveRetryBlocksIndex() throws Exception {
        String cookie = newUserCookie("am");
        String blockedCourse = createCourse(cookie, "索引阻止重试-" + System.nanoTime());
        DocumentRow blockedDoc = importError(cookie, blockedCourse);
        String jobId = "job-" + Json.id();
        String runId = "run-" + Json.id();
        long now = System.currentTimeMillis();
        db.createIndexJob(jobId, blockedCourse, db.getCourseOwner(blockedCourse),
                1, 0, 1, 0, 120000, "offline", now);
        db.createIndexRun(runId, jobId, 1, null, 0, now);
        db.markIndexJobCurrentRun(jobId, runId, now);

        JsonNodeResult blocked = retryPost(cookie, blockedCourse, blockedDoc.id(),
                "key-blocked-" + System.nanoTime());
        assertEquals(409, blocked.status());
        assertEquals("COURSE_CONTENT_CHANGING", blocked.text("code"));
        assertEquals(0, queryLong("SELECT COUNT(*) FROM document_retry WHERE document_id=?",
                blockedDoc.id()));

        String retryCourse = createCourse(cookie, "重试阻止索引-" + System.nanoTime());
        DocumentRow retryDoc = importError(cookie, retryCourse);
        long acceptedAt = System.currentTimeMillis();
        executeSql("INSERT INTO document_retry(retry_id,document_id,request_key,status,error,"
                + "created_at,started_at,finished_at) VALUES('retry-direct-" + retryDoc.id()
                + "','" + retryDoc.id() + "','direct-key','RETRYING',NULL,"
                + acceptedAt + "," + acceptedAt + ",NULL)");
        executeSql("UPDATE document SET status='PROCESSING', retry_count=retry_count+1 WHERE id='"
                + retryDoc.id() + "'");

        JsonNodeResult indexBlocked = perform(post("/api/courses/{c}/index", retryCourse)
                .cookie(cookieOf(cookie)).contentType(MediaType.APPLICATION_JSON).content("{}"));
        assertEquals(409, indexBlocked.status(), indexBlocked.body());
        assertEquals("COURSE_CONTENT_CHANGING", indexBlocked.text("code"));
        assertEquals(null, db.currentIndexJob(retryCourse), "冲突请求不得创建索引任务");
    }

    @Test
    void restartRecoveryTurnsRetryingIntoRetryableErrorAndKeepsSource() throws Exception {
        String cookie = newUserCookie("ac");
        String courseId = createCourse(cookie, "重试恢复-" + System.nanoTime());
        DocumentRow doc = importError(cookie, courseId);
        Path source = sourcePath(doc);
        long now = System.currentTimeMillis();
        executeSql("INSERT INTO document_retry(retry_id,document_id,request_key,status,error,"
                + "created_at,started_at,finished_at) VALUES('retry-crash-" + doc.id()
                + "','" + doc.id() + "','crash-key','RETRYING',NULL,"
                + now + "," + now + ",NULL)");
        executeSql("UPDATE document SET status='PROCESSING', retry_count=retry_count+1 WHERE id='"
                + doc.id() + "'");

        recovery.recover();

        assertEquals("ERROR", db.getDocument(doc.id()).status());
        assertEquals(1, storageInfo(doc.id()).retryCount());
        assertNotNull(storageInfo(doc.id()).retrySourceKey(), "恢复必须保留来源");
        assertTrue(Files.isRegularFile(source));
        assertTrue(db.chunksOfDocument(doc.id()).isEmpty(), "崩溃恢复后不得出现半批片段");

        JsonNodeResult view = getDocument(cookie, courseId, doc.id());
        assertEquals(200, view.status());
        assertTrue(view.json().path("retryable").asBoolean(), "恢复后应可再次重试");
        assertEquals("ERROR", view.json().path("retryStatus").asText());
        assertEquals(1, view.json().path("retryCount").asInt());
        assertEquals("重试中断，请重新重试", view.json().path("lastRetryError").asText());

        JsonNodeResult accepted = retryPost(cookie, courseId, doc.id(),
                "key-after-recover-" + System.nanoTime());
        assertEquals(200, accepted.status(), accepted.body());
        assertEquals("RETRYING", accepted.text("status"));
        assertFalse(accepted.json().path("duplicate").asBoolean());
        assertEquals(2, accepted.json().path("document").path("retryCount").asInt());

        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline
                && "RETRYING".equals(latestStatus(doc.id()))) {
            Thread.sleep(20);
        }
        assertEquals("ERROR", latestStatus(doc.id()), "坏来源再次重试应真实失败");
        assertTrue(db.chunksOfDocument(doc.id()).isEmpty(), "失败重试不得留下半批片段");
    }

    @Test
    void duplicateNetworkRetryReturnsSameResultAndSingleDocumentShowsLatestStatus() throws Exception {
        String cookie = newUserCookie("ai");
        String courseId = createCourse(cookie, "重试接口幂等-" + System.nanoTime());
        DocumentRow doc = importError(cookie, courseId);
        String key = "key-api-idem-" + System.nanoTime();

        JsonNodeResult first = retryPost(cookie, courseId, doc.id(), key);
        assertEquals(200, first.status(), first.body());
        assertFalse(first.json().path("duplicate").asBoolean());
        JsonNodeResult second = retryPost(cookie, courseId, doc.id(), key);
        assertEquals(200, second.status(), second.body());
        assertTrue(second.json().path("duplicate").asBoolean());
        assertEquals(1, second.json().path("document").path("retryCount").asInt());
        assertEquals(1, queryLong("SELECT COUNT(*) FROM document_retry WHERE document_id=?", doc.id()));
        assertEquals(1, storageInfo(doc.id()).retryCount());

        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline
                && "RETRYING".equals(latestStatus(doc.id()))) {
            Thread.sleep(20);
        }
        assertEquals("ERROR", latestStatus(doc.id()));

        JsonNodeResult view = getDocument(cookie, courseId, doc.id());
        assertEquals(200, view.status());
        assertEquals("ERROR", view.json().path("retryStatus").asText());
        assertTrue(view.json().path("lastRetryError").asText().startsWith("解析失败"));
        assertEquals(1, view.json().path("retryCount").asInt());
        assertTrue(view.json().path("retryable").asBoolean());
    }

    @Test
    void retryInAnotherCourseDoesNotBlockThisCourse() throws Exception {
        String cookie = newUserCookie("ax");
        String courseA = createCourse(cookie, "跨课程重试A-" + System.nanoTime());
        String courseB = createCourse(cookie, "跨课程重试B-" + System.nanoTime());
        DocumentRow docA = importError(cookie, courseA);
        DocumentRow docB = importError(cookie, courseB);
        long now = System.currentTimeMillis();
        executeSql("INSERT INTO document_retry(retry_id,document_id,request_key,status,error,"
                + "created_at,started_at,finished_at) VALUES('retry-cross-" + docA.id()
                + "','" + docA.id() + "','cross-key','RETRYING',NULL,"
                + now + "," + now + ",NULL)");
        executeSql("UPDATE document SET status='PROCESSING', retry_count=retry_count+1 WHERE id='"
                + docA.id() + "'");

        JsonNodeResult accepted = retryPost(cookie, courseB, docB.id(),
                "key-cross-b-" + System.nanoTime());
        assertEquals(200, accepted.status(), accepted.body());
        assertEquals("RETRYING", accepted.text("status"));
    }

    // ---------------- 辅助 ----------------

    private Map<String, DocumentRow> importZip(String cookie, String courseId) throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("课件/正常.docx",
                docx("正常章节", "定义：用于对照的稳定知识点。"));
        entries.put("课件/损坏.docx", BROKEN_BYTES);
        JsonNodeResult uploaded = uploadLiteralZip(cookie, courseId, "materials.zip", zip(entries));
        assertEquals(200, uploaded.status(), uploaded.body());
        awaitImportDone(cookie, courseId);
        Map<String, DocumentRow> map = new LinkedHashMap<>();
        for (DocumentRow doc : db.listDocuments(courseId)) {
            map.put(doc.relPath(), doc);
        }
        return map;
    }

    private DocumentRow importError(String cookie, String courseId) throws Exception {
        DocumentRow broken = importZip(cookie, courseId).get("课件/损坏.docx");
        assertNotNull(broken);
        assertEquals("ERROR", broken.status());
        return broken;
    }

    private JsonNodeResult retryPost(String cookie, String courseId, String documentId,
                                     String key) throws Exception {
        MockHttpServletRequestBuilder builder = post(
                "/api/courses/{c}/documents/{d}/retry", courseId, documentId)
                .cookie(cookieOf(cookie));
        if (key != null) {
            builder.header("Idempotency-Key", key);
        }
        return perform(builder);
    }

    private JsonNodeResult getDocument(String cookie, String courseId, String documentId)
            throws Exception {
        return perform(get("/api/courses/{c}/documents/{d}", courseId, documentId)
                .cookie(cookieOf(cookie)));
    }

    private String latestStatus(String documentId) {
        var retry = db.latestDocumentRetry(documentId);
        return retry == null ? null : retry.status();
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

    private void assertUnchanged(String documentId, String expectedStatus) throws Exception {
        assertEquals(expectedStatus, db.getDocument(documentId).status());
        assertEquals(0, storageInfo(documentId).retryCount());
        assertEquals(0, queryLong("SELECT COUNT(*) FROM document_retry WHERE document_id=?",
                documentId));
    }
}