package com.examhelper.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.UploadSessionRow;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/** 6.1/6.5：会话创建幂等、参数校验、列表隔离、归属与过期、内容变更准入。 */
class UploadSessionTest extends UploadTestSupport {

    @Test
    void createIsIdempotentAndListsOnlyOwnActiveSessions() throws Exception {
        String cookie = newUserCookie("sess");
        String courseId = createCourse(cookie, "会话课程");
        UUID token = UUID.randomUUID();
        long fileSize = 2L * MIB + 100;

        JsonNodeResult first = createSession(cookie, courseId, "第1章.zip", fileSize, MIB, 3,
                token);
        assertEquals(200, first.status(), first.body());
        String uploadId = first.text("uploadId");
        assertFalse(uploadId.isBlank());
        assertEquals("UPLOADING", first.text("status"));
        assertEquals(3, first.json().path("totalChunks").asInt());
        assertEquals(0, first.json().path("receivedChunks").asInt());
        assertEquals(0, first.json().path("confirmedChunks").size());
        assertTrue(first.json().path("expiresAt").asLong() > System.currentTimeMillis());
        assertFalse(first.body().contains(dataDir().toString()), "响应不得包含服务器路径");

        JsonNodeResult repeat = createSession(cookie, courseId, "第1章.zip", fileSize, MIB, 3,
                token);
        assertEquals(200, repeat.status(), repeat.body());
        assertEquals(uploadId, repeat.text("uploadId"), "同 token 同元数据必须返回原会话");

        JsonNodeResult conflict = createSession(cookie, courseId, "第2章.zip", fileSize, MIB, 3,
                token);
        assertEquals(409, conflict.status());
        assertEquals("UPLOAD_SESSION_CONFLICT", conflict.text("code"));

        String completedId = createSession(cookie, courseId, "旧包.zip", 2L * MIB, MIB, 2)
                .text("uploadId");
        executeSql("UPDATE upload_session SET status='COMPLETED' WHERE upload_id='"
                + completedId + "'");
        String foreignId = insertSessionRow(courseId, "someone-else", UUID.randomUUID().toString());

        JsonNodeResult list = listSessions(cookie, courseId);
        assertEquals(200, list.status());
        assertEquals(1, list.json().size(), "列表只返回本人活动会话");
        assertEquals(uploadId, list.json().get(0).path("uploadId").asText());
        assertEquals(0, list.json().get(0).path("confirmedChunks").size(), "列表不返回完整片清单");
        assertFalse(list.body().contains(foreignId));
        assertFalse(list.body().contains(dataDir().toString()));
    }

    @Test
    void invalidCreateParametersAreRejected() throws Exception {
        String cookie = newUserCookie("valid");
        String courseId = createCourse(cookie, "校验课程");

        assertEquals(400, createSession(cookie, courseId, "notes.pdf", 2L * MIB, MIB, 3).status());
        assertEquals(400, createSession(cookie, courseId, "a/b.zip", 2L * MIB, MIB, 3).status());
        assertEquals(400, createSession(cookie, courseId, "a.zip", 0, MIB, 1).status());
        assertEquals(400, createSession(cookie, courseId, "a.zip", 2L * MIB,
                512 * 1024, 4).status());
        assertEquals(400, createSession(cookie, courseId, "a.zip", 2L * MIB, MIB, 4).status());
        assertEquals(400, createSession(cookie, courseId, "a.zip", 2L * MIB, MIB, 3,
                null).status());

        JsonNodeResult tooLarge = createSession(cookie, courseId, "big.zip",
                201L * MIB, 8 * MIB, 26);
        assertEquals(413, tooLarge.status(), tooLarge.body());
        assertEquals("UPLOAD_TOO_LARGE", tooLarge.text("code"));

        JsonNodeResult badToken = perform(MockMvcRequestBuilders
                .post("/api/courses/{c}/upload-sessions", courseId).cookie(cookieOf(cookie))
                .contentType("application/json")
                .content("{\"fileName\":\"a.zip\",\"fileSize\":100,\"lastModified\":1,"
                        + "\"chunkSize\":1048576,\"totalChunks\":1,"
                        + "\"clientToken\":\"not-a-uuid\"}"));
        assertEquals(400, badToken.status());
        assertEquals("INVALID_REQUEST", badToken.text("code"));

    }

    @Test
    void otherUsersAdminAndExpiredSessionsAreHandled() throws Exception {
        String ownerCookie = newUserCookie("owna");
        String courseId = createCourse(ownerCookie, "归属课程");
        String uploadId = createSession(ownerCookie, courseId, "资料.zip", 2L * MIB, MIB, 2)
                .text("uploadId");

        JsonNodeResult ownerDetail = detail(ownerCookie, courseId, uploadId);
        assertEquals(200, ownerDetail.status());
        assertFalse(ownerDetail.body().contains(dataDir().toString()));

        String otherCookie = newUserCookie("ownb");
        assertEquals(404, detail(otherCookie, courseId, uploadId).status(),
                "他人不得读取会话");

        String adminCookie = login("admin", "AdminPass123");
        assertEquals(404, detail(adminCookie, courseId, uploadId).status(),
                "管理员不豁免课程所有者校验");

        String foreignId = insertSessionRow(courseId, "someone-else",
                UUID.randomUUID().toString());
        assertEquals(404, detail(ownerCookie, courseId, foreignId).status(),
                "同一课程内他人会话同样 404");
        assertEquals(404, detail(ownerCookie, courseId, "nosuchupload1").status());

        executeSql("UPDATE upload_session SET expires_at=1 WHERE upload_id='" + uploadId + "'");
        JsonNodeResult expired = detail(ownerCookie, courseId, uploadId);
        assertEquals(410, expired.status());
        assertEquals("UPLOAD_SESSION_EXPIRED", expired.text("code"));

        JsonNodeResult expiredComplete = complete(ownerCookie, courseId, uploadId);
        assertEquals(410, expiredComplete.status());
    }

    @Test
    void indexOrRetryInProgressBlocksCompleteOnlyForThatCourse() throws Exception {
        String cookie = newUserCookie("guard");
        String courseA = createCourse(cookie, "冲突课程A");
        String courseB = createCourse(cookie, "冲突课程B");
        byte[] zip = mixedZip();
        int totalChunks = (int) ((zip.length + (long) MIB - 1) / MIB);
        assertEquals(2, totalChunks);
        String uploadA = createSession(cookie, courseA, "a.zip", zip.length, MIB, totalChunks)
                .text("uploadId");
        String uploadB = createSession(cookie, courseB, "b.zip", zip.length, MIB, totalChunks)
                .text("uploadId");
        putAllChunks(cookie, courseA, uploadA, zip, MIB);
        putAllChunks(cookie, courseB, uploadB, zip, MIB);

        String guardJobId = "job-guard-" + uploadA;
        String guardRunId = "run-guard-" + uploadA;
        long guardNow = System.currentTimeMillis();
        db.createIndexJob(guardJobId, courseA, db.getCourseOwner(courseA),
                1, 0, 1, 0, 120000, "offline", guardNow);
        db.createIndexRun(guardRunId, guardJobId, 1, null, 0, guardNow);
        db.markIndexJobCurrentRun(guardJobId, guardRunId, guardNow);

        JsonNodeResult blocked = complete(cookie, courseA, uploadA);
        assertEquals(409, blocked.status());
        assertEquals("COURSE_CONTENT_CHANGING", blocked.text("code"));
        assertEquals(totalChunks, db.countUploadChunks(uploadA), "冲突请求不得损坏已确认分片");
        assertEquals(0, queryLong(
                "SELECT COUNT(*) FROM import_job WHERE upload_session_id=?", uploadA));

        JsonNodeResult otherCourse = complete(cookie, courseB, uploadB);
        assertEquals(200, otherCourse.status(), otherCourse.body());
        assertEquals("COMPLETED", otherCourse.text("status"));
        awaitImportDone(cookie, courseB, 120_000);

        String retryDocId = com.examhelper.util.Json.id();
        DocumentRow doc = new DocumentRow(retryDocId, courseB, "retry-" + retryDocId + ".docx",
                "docx", "LECTURE", 1, 10, 10, 0, "解析失败", "ERROR", 10, 0, 0);
        db.insertDocument(doc, "sha-retry-" + retryDocId);
        executeSql("INSERT INTO document_retry(retry_id,document_id,request_key,status,created_at)"
                + " VALUES('retry-" + retryDocId + "','" + retryDocId + "','key-1','RETRYING',1)");
        String uploadC = createSession(cookie, courseB, "c.zip", zip.length, MIB, totalChunks)
                .text("uploadId");
        putAllChunks(cookie, courseB, uploadC, zip, MIB);
        JsonNodeResult retryBlocked = complete(cookie, courseB, uploadC);
        assertEquals(409, retryBlocked.status());
        assertEquals("COURSE_CONTENT_CHANGING", retryBlocked.text("code"));
        assertEquals(totalChunks, db.countUploadChunks(uploadC));
    }

    @Test
    void importInProgressBlocksCompleteWithoutLosingChunks() throws Exception {
        String cookie = newUserCookie("import");
        String courseA = createCourse(cookie, "导入互斥A");
        String courseB = createCourse(cookie, "导入互斥B");
        byte[] zip = smallValidZip();
        String uploadA = createSession(cookie, courseA, "a.zip", zip.length, MIB, 1)
                .text("uploadId");
        String uploadB = createSession(cookie, courseB, "b.zip", zip.length, MIB, 1)
                .text("uploadId");
        assertEquals(200, putChunk(cookie, courseA, uploadA, 0, zip, null).status());
        assertEquals(200, putChunk(cookie, courseB, uploadB, 0, zip, null).status());

        JsonNodeResult started = uploadLiteralZip(cookie, courseA, "batch.zip", manyDocxZip(150));
        assertEquals(200, started.status(), started.body());

        JsonNodeResult blocked = complete(cookie, courseA, uploadA);
        assertEquals(409, blocked.status(), blocked.body());
        assertEquals("COURSE_CONTENT_CHANGING", blocked.text("code"));
        assertEquals(1, db.countUploadChunks(uploadA));

        JsonNodeResult otherCourse = complete(cookie, courseB, uploadB);
        assertEquals(200, otherCourse.status(), otherCourse.body());
        assertEquals("COMPLETED", otherCourse.text("status"));

        awaitImportDone(cookie, courseA, 120_000);
        awaitImportDone(cookie, courseB, 120_000);

        JsonNodeResult retried = complete(cookie, courseA, uploadA);
        assertEquals(200, retried.status(), retried.body());
        assertEquals("COMPLETED", retried.text("status"));
        awaitImportDone(cookie, courseA, 60_000);
    }

    private String insertSessionRow(String courseId, String ownerId, String clientToken) {
        long now = System.currentTimeMillis();
        String uploadId = com.examhelper.util.Json.id();
        db.insertUploadSession(new UploadSessionRow(uploadId, courseId, ownerId, clientToken,
                "foreign.zip", 2L * MIB, LAST_MODIFIED, MIB, 2, 0, "UPLOADING", null, null,
                null, now, now, now + 3600_000L, null));
        return uploadId;
    }
}