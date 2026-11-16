package com.examhelper.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import org.junit.jupiter.api.Test;

/** 6.2：分片乱序补齐、幂等、冲突不覆盖、完整性、限额、未完成与状态过期。 */
class UploadChunkTest extends UploadTestSupport {

    @Test
    void outOfOrderUploadIsIdempotentAndReconciled() throws Exception {
        String cookie = newUserCookie("chunks");
        String courseId = createCourse(cookie, "分片课程");
        long fileSize = 2L * MIB + 100;
        String uploadId = createSession(cookie, courseId, "课件.zip", fileSize, MIB, 3)
                .text("uploadId");
        byte[] c0 = randomBytes(MIB, 1);
        byte[] c1 = randomBytes(MIB, 2);
        byte[] c2 = randomBytes(100, 3);

        JsonNodeResult last = putChunk(cookie, courseId, uploadId, 2, c2, null);
        assertEquals(200, last.status(), last.body());
        assertEquals(1, last.json().path("receivedChunks").asInt());
        assertEquals(sha256(c2), last.text("sha256"), "sha256 必须为服务端计算值");
        assertFalse(last.json().path("duplicate").asBoolean());

        JsonNodeResult repeat = putChunk(cookie, courseId, uploadId, 2, c2, null);
        assertEquals(200, repeat.status());
        assertTrue(repeat.json().path("duplicate").asBoolean());
        assertEquals(1, repeat.json().path("receivedChunks").asInt(), "重复片不得增加计数");

        assertEquals(200, putChunk(cookie, courseId, uploadId, 1, c1, null).status());
        assertEquals(200, putChunk(cookie, courseId, uploadId, 0, c0, null).status());

        JsonNodeResult detail = detail(cookie, courseId, uploadId);
        assertEquals(200, detail.status());
        assertEquals(3, detail.json().path("receivedChunks").asInt());
        assertEquals(3, detail.json().path("confirmedChunks").size());
        for (int i = 0; i < 3; i++) {
            assertEquals(i, detail.json().path("confirmedChunks").get(i).asInt());
        }
        assertEquals(3, db.countUploadChunks(uploadId));
        assertEquals(3, queryLong(
                "SELECT received_chunks FROM upload_session WHERE upload_id=?", uploadId),
                "received_chunks 快表必须与 COUNT(upload_chunk) 对账");
        assertTrue(Files.isRegularFile(storage.chunkFile(uploadId, 0)));
        assertEquals(MIB, Files.size(storage.chunkFile(uploadId, 1)));
        assertEquals(100, Files.size(storage.chunkFile(uploadId, 2)));
    }

    @Test
    void conflictingChunkNeverOverwritesConfirmedBytes() throws Exception {
        String cookie = newUserCookie("conflict");
        String courseId = createCourse(cookie, "冲突课程");
        String uploadId = createSession(cookie, courseId, "课件.zip", MIB + 10L, MIB, 2)
                .text("uploadId");
        byte[] original = randomBytes(MIB, 11);
        byte[] other = randomBytes(MIB, 12);

        assertEquals(200, putChunk(cookie, courseId, uploadId, 0, original, null).status());
        JsonNodeResult conflict = putChunk(cookie, courseId, uploadId, 0, other, null);
        assertEquals(409, conflict.status());
        assertEquals("CHUNK_CONFLICT", conflict.text("code"));
        assertEquals(1, db.countUploadChunks(uploadId));
        assertEquals(sha256(original), db.getUploadChunk(uploadId, 0).sha256());
        assertEquals(sha256(original), storage.sha256(storage.chunkFile(uploadId, 0)),
                "已确认分片文件不得被覆盖");

        Files.delete(storage.chunkFile(uploadId, 0));
        JsonNodeResult repaired = putChunk(cookie, courseId, uploadId, 0, original, null);
        assertEquals(200, repaired.status());
        assertTrue(repaired.json().path("duplicate").asBoolean());
        assertEquals(1, repaired.json().path("receivedChunks").asInt(), "补登记不得增加计数");
        assertTrue(Files.isRegularFile(storage.chunkFile(uploadId, 0)), "缺失文件应被同哈希重写");
        assertEquals(sha256(original), storage.sha256(storage.chunkFile(uploadId, 0)));
    }

    @Test
    void integrityAndLimitsRejectWithoutRegistration() throws Exception {
        String cookie = newUserCookie("integrity");
        String courseId = createCourse(cookie, "完整性课程");
        String uploadId = createSession(cookie, courseId, "课件.zip", 2L * MIB, MIB, 2)
                .text("uploadId");

        JsonNodeResult shortChunk = putChunk(cookie, courseId, uploadId, 0,
                randomBytes(MIB - 1, 21), null);
        assertEquals(400, shortChunk.status());
        assertEquals("CHUNK_INTEGRITY_ERROR", shortChunk.text("code"));

        JsonNodeResult tooLarge = putChunk(cookie, courseId, uploadId, 0,
                randomBytes(MIB + 1, 22), null);
        assertEquals(413, tooLarge.status());
        assertEquals("CHUNK_TOO_LARGE", tooLarge.text("code"));

        JsonNodeResult badHeader = putChunk(cookie, courseId, uploadId, 0,
                randomBytes(MIB, 23), "zzz");
        assertEquals(400, badHeader.status());
        assertEquals("CHUNK_INTEGRITY_ERROR", badHeader.text("code"));

        byte[] data = randomBytes(MIB, 24);
        JsonNodeResult tampered = putChunk(cookie, courseId, uploadId, 0, data,
                sha256(randomBytes(MIB, 99)));
        assertEquals(400, tampered.status());
        assertEquals("CHUNK_INTEGRITY_ERROR", tampered.text("code"));
        assertEquals(0, db.countUploadChunks(uploadId), "校验失败不得登记分片");

        JsonNodeResult accepted = putChunk(cookie, courseId, uploadId, 0, data, sha256(data));
        assertEquals(200, accepted.status());
        assertEquals(1, accepted.json().path("receivedChunks").asInt());
        assertEquals(sha256(data), accepted.text("sha256"));
    }

    @Test
    void incompleteStateExpiryAndOwnershipAreEnforced() throws Exception {
        String cookie = newUserCookie("state");
        String courseId = createCourse(cookie, "状态课程");
        String uploadId = createSession(cookie, courseId, "课件.zip", MIB + 10L, MIB, 2)
                .text("uploadId");
        assertEquals(200, putChunk(cookie, courseId, uploadId, 0, randomBytes(MIB, 31), null)
                .status());

        JsonNodeResult incomplete = complete(cookie, courseId, uploadId);
        assertEquals(409, incomplete.status());
        assertEquals("UPLOAD_INCOMPLETE", incomplete.text("code"));
        assertEquals("UPLOADING", db.getUploadSession(uploadId).status());
        assertEquals(0, queryLong(
                "SELECT COUNT(*) FROM import_job WHERE upload_session_id=?", uploadId));

        executeSql("UPDATE upload_session SET expires_at=1 WHERE upload_id='" + uploadId + "'");
        JsonNodeResult expired = putChunk(cookie, courseId, uploadId, 1, randomBytes(10, 32), null);
        assertEquals(410, expired.status());
        assertEquals("UPLOAD_SESSION_EXPIRED", expired.text("code"));
        assertEquals(1, db.countUploadChunks(uploadId), "过期后不得写入新分片");

        byte[] zip = smallValidZip();
        String completedId = createSession(cookie, courseId, "小包.zip", zip.length, MIB, 1)
                .text("uploadId");
        assertEquals(200, putChunk(cookie, courseId, completedId, 0, zip, null).status());
        JsonNodeResult done = complete(cookie, courseId, completedId);
        assertEquals(200, done.status(), done.body());
        assertEquals("COMPLETED", done.text("status"));
        awaitImportDone(cookie, courseId);

        JsonNodeResult afterComplete = putChunk(cookie, courseId, completedId, 0, zip, null);
        assertEquals(409, afterComplete.status());
        assertEquals("UPLOAD_SESSION_CONFLICT", afterComplete.text("code"));

        String otherCookie = newUserCookie("stateb");
        assertEquals(404, detail(otherCookie, courseId, uploadId).status());
        assertEquals(404, putChunk(otherCookie, courseId, uploadId, 1, randomBytes(10, 33), null)
                .status());
    }

    @Test
    void resentCompleteAfterNetworkTimeoutKeepsSingleImportJob() throws Exception {
        String cookie = newUserCookie("complete");
        String courseId = createCourse(cookie, "完成幂等课程");
        byte[] zip = smallValidZip();
        String uploadId = createSession(cookie, courseId, "小包.zip", zip.length, MIB, 1)
                .text("uploadId");
        assertEquals(200, putChunk(cookie, courseId, uploadId, 0, zip, null).status());

        JsonNodeResult first = complete(cookie, courseId, uploadId);
        assertEquals(200, first.status(), first.body());
        assertEquals("COMPLETED", first.text("status"));
        assertFalse(first.json().path("duplicate").asBoolean());
        String importJobId = first.text("importJobId");
        assertEquals(1, queryLong(
                "SELECT COUNT(*) FROM import_job WHERE upload_session_id=?", uploadId));

        JsonNodeResult resent = complete(cookie, courseId, uploadId);
        assertEquals(200, resent.status(), resent.body());
        assertTrue(resent.json().path("duplicate").asBoolean(), "重复 complete 必须返回同一事实");
        assertEquals(importJobId, resent.text("importJobId"), "不得创建第二个导入任务");

        awaitImportDone(cookie, courseId);
        JsonNodeResult afterDone = complete(cookie, courseId, uploadId);
        assertEquals(200, afterDone.status());
        assertTrue(afterDone.json().path("duplicate").asBoolean());
        assertEquals(importJobId, afterDone.text("importJobId"));
        assertEquals(1, queryLong(
                "SELECT COUNT(*) FROM import_job WHERE upload_session_id=?", uploadId),
                "网络超时后的重复 complete 不得产生第二条业务事实");
        assertEquals("COMPLETED", db.getUploadSession(uploadId).status());
    }

    @Test
    void originalFileNameNeverBecomesFilesystemPath() throws Exception {
        String cookie = newUserCookie("naming");
        String courseId = createCourse(cookie, "命名课程");
        String fileName = "第1章-概率..zip";
        String uploadId = createSession(cookie, courseId, fileName, MIB, MIB, 1)
                .text("uploadId");
        assertEquals(200, putChunk(cookie, courseId, uploadId, 0, randomBytes(MIB, 41), null)
                .status());

        assertTrue(Files.isRegularFile(storage.chunkFile(uploadId, 0)), "分片路径只由 uploadId 决定");
        assertFalse(Files.exists(storage.root().resolve(fileName)), "原始文件名不得成为路径");
        JsonNodeResult detail = detail(cookie, courseId, uploadId);
        assertEquals(200, detail.status());
        assertFalse(detail.body().contains(storage.root().toString()));
        assertFalse(detail.body().contains("upload-sessions/"), "响应不得暴露内部存储键");
    }
}