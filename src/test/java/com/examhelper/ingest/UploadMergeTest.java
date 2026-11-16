package com.examhelper.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.model.Models.DocumentRow;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 6.3：合并校验、唯一导入、幂等、非法 zip / zip slip / 条目上限、分片清理。 */
class UploadMergeTest extends UploadTestSupport {

    @Test
    void completeMergesImportsOnceAndCleansChunks() throws Exception {
        String cookie = newUserCookie("merge");
        String courseId = createCourse(cookie, "合并课程");
        byte[] zip = mixedZip();
        int totalChunks = (int) ((zip.length + (long) MIB - 1) / MIB);
        assertEquals(2, totalChunks);
        String uploadId = createSession(cookie, courseId, "资料.zip", zip.length, MIB,
                totalChunks).text("uploadId");
        putAllChunks(cookie, courseId, uploadId, zip, MIB);

        JsonNodeResult result = complete(cookie, courseId, uploadId);
        assertEquals(200, result.status(), result.body());
        assertEquals("COMPLETED", result.text("status"));
        assertFalse(result.json().path("duplicate").asBoolean());
        String importJobId = result.text("importJobId");
        assertFalse(importJobId.isBlank());
        assertEquals(sha256(zip), result.text("archiveSha256"), "整包 SHA-256 必须与合并内容一致");

        awaitImportDone(cookie, courseId, 120_000);

        Map<String, String> byPath = new LinkedHashMap<>();
        for (DocumentRow doc : documents(courseId)) {
            byPath.put(doc.relPath(), doc.status());
        }
        assertEquals(5, byPath.size());
        assertEquals("OK", byPath.get("课件/第一章.docx"));
        assertEquals("SKIPPED", byPath.get("课件/源码.java"));
        assertEquals("LOW_TEXT", byPath.get("课件/扫描页.docx"));
        assertEquals("ERROR", byPath.get("课件/损坏.docx"));
        assertEquals("SKIPPED", byPath.get("说明.bin"));
        assertTrue(statusOf(courseId, "课件/源码.java").skipReason().contains("白名单"));
        assertTrue(statusOf(courseId, "课件/损坏.docx").skipReason().contains("解析失败"));

        assertEquals(1, queryLong(
                "SELECT COUNT(*) FROM import_job WHERE upload_session_id=?", uploadId),
                "一个上传会话最多一个导入任务");
        assertEquals(0, db.countUploadChunks(uploadId), "成功后必须清空分片登记");
        assertFalse(Files.exists(storage.chunkDir(uploadId)), "分片文件应被清理");
        assertFalse(Files.exists(storage.mergedFile(uploadId)), "合并包应被清理");
        String sessionStatus = queryString(
                "SELECT status FROM upload_session WHERE upload_id=?", uploadId);
        assertEquals("COMPLETED", sessionStatus, "COMPLETED 仅保留元数据");

        JsonNodeResult duplicate = complete(cookie, courseId, uploadId);
        assertEquals(200, duplicate.status());
        assertTrue(duplicate.json().path("duplicate").asBoolean());
        assertEquals(importJobId, duplicate.text("importJobId"));
        assertEquals(1, queryLong(
                "SELECT COUNT(*) FROM import_job WHERE upload_session_id=?", uploadId));

        JsonNodeResult afterComplete = putChunk(cookie, courseId, uploadId, 0, zip, null);
        assertEquals(409, afterComplete.status());
    }

    @Test
    void mergedImportMatchesWholeZipUpload() throws Exception {
        String cookie = newUserCookie("compare");
        String mergedCourse = createCourse(cookie, "分片导入课程");
        String wholeCourse = createCourse(cookie, "整包导入课程");
        byte[] zip = mixedZip();
        int totalChunks = (int) ((zip.length + (long) MIB - 1) / MIB);
        String uploadId = createSession(cookie, mergedCourse, "资料.zip", zip.length, MIB,
                totalChunks).text("uploadId");
        putAllChunks(cookie, mergedCourse, uploadId, zip, MIB);
        assertEquals(200, complete(cookie, mergedCourse, uploadId).status());

        JsonNodeResult whole = uploadLiteralZip(cookie, wholeCourse, "资料.zip", zip);
        assertEquals(200, whole.status(), whole.body());

        awaitImportDone(cookie, mergedCourse, 120_000);
        awaitImportDone(cookie, wholeCourse, 120_000);

        assertEquals(signature(documents(mergedCourse)), signature(documents(wholeCourse)),
                "分片合并导入结果应与整包上传一致（状态与原因）");
    }

    @Test
    void invalidZipZipSlipAndEntryLimitNeverCreateImportJob() throws Exception {
        String cookie = newUserCookie("invalid");

        String garbageCourse = createCourse(cookie, "非法包课程");
        byte[] garbage = "this is not a zip archive".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String garbageId = createSession(cookie, garbageCourse, "坏包.zip", garbage.length, MIB, 1)
                .text("uploadId");
        putAllChunks(cookie, garbageCourse, garbageId, garbage, MIB);
        JsonNodeResult bad = complete(cookie, garbageCourse, garbageId);
        assertEquals(400, bad.status(), bad.body());
        assertEquals("INVALID_ZIP", bad.text("code"));
        assertEquals("UPLOADING", db.getUploadSession(garbageId).status(), "失败后可重新完成");
        assertEquals(1, db.countUploadChunks(garbageId), "非法包不得丢分片");
        assertEquals(0, queryLong(
                "SELECT COUNT(*) FROM import_job WHERE upload_session_id=?", garbageId));

        String slipCourse = createCourse(cookie, "穿越包课程");
        Map<String, byte[]> slip = new LinkedHashMap<>();
        slip.put("../evil.txt", "escape".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        slip.put("正常.docx", docx("第一章 正常内容"));
        byte[] slipZip = zip(slip);
        String slipId = createSession(cookie, slipCourse, "穿越.zip", slipZip.length, MIB, 1)
                .text("uploadId");
        putAllChunks(cookie, slipCourse, slipId, slipZip, MIB);
        JsonNodeResult slipResult = complete(cookie, slipCourse, slipId);
        assertEquals(400, slipResult.status(), slipResult.body());
        assertEquals("INVALID_ZIP", slipResult.text("code"));
        assertEquals("UPLOADING", db.getUploadSession(slipId).status());
        assertEquals(0, queryLong(
                "SELECT COUNT(*) FROM import_job WHERE upload_session_id=?", slipId));
        assertFalse(Files.exists(storage.sessionDir(slipId).resolve("evil.txt")),
                "穿越文件不得落盘");

        String hugeCourse = createCourse(cookie, "条目包课程");
        Map<String, byte[]> huge = new LinkedHashMap<>();
        for (int i = 0; i < 4001; i++) {
            huge.put("files/f" + i + ".txt", new byte[0]);
        }
        byte[] hugeZip = zip(huge);
        int hugeChunks = (int) ((hugeZip.length + (long) MIB - 1) / MIB);
        String hugeId = createSession(cookie, hugeCourse, "条目.zip", hugeZip.length, MIB,
                hugeChunks).text("uploadId");
        putAllChunks(cookie, hugeCourse, hugeId, hugeZip, MIB);
        JsonNodeResult hugeResult = complete(cookie, hugeCourse, hugeId);
        assertEquals(400, hugeResult.status(), hugeResult.body());
        assertEquals("ZIP_TOO_MANY_ENTRIES", hugeResult.text("code"));
        assertEquals(0, queryLong(
                "SELECT COUNT(*) FROM import_job WHERE upload_session_id=?", hugeId));
    }

    @Test
    void mergingSessionReturnsCurrentStateWithoutSecondImport() throws Exception {
        String cookie = newUserCookie("merging");
        String courseId = createCourse(cookie, "合并中课程");
        byte[] zip = smallValidZip();
        String uploadId = createSession(cookie, courseId, "资料.zip", zip.length, MIB, 1)
                .text("uploadId");
        putAllChunks(cookie, courseId, uploadId, zip, MIB);
        executeSql("UPDATE upload_session SET status='MERGING' WHERE upload_id='" + uploadId + "'");

        JsonNodeResult result = complete(cookie, courseId, uploadId);
        assertEquals(200, result.status(), result.body());
        assertEquals("MERGING", result.text("status"));
        assertTrue(result.json().path("duplicate").asBoolean());
        assertEquals(0, queryLong(
                "SELECT COUNT(*) FROM import_job WHERE upload_session_id=?", uploadId));
        assertEquals(1, db.countUploadChunks(uploadId));
    }

    private DocumentRow statusOf(String courseId, String relPath) {
        return documents(courseId).stream()
                .filter(d -> d.relPath().equals(relPath))
                .findFirst().orElseThrow();
    }

    private Map<String, String> signature(java.util.List<DocumentRow> docs) {
        Map<String, String> result = new java.util.TreeMap<>();
        for (DocumentRow doc : docs) {
            result.put(doc.relPath(), doc.status() + "|" + doc.skipReason());
        }
        return result;
    }

    private String queryString(String sql, Object... args) throws Exception {
        try (var conn = java.sql.DriverManager.getConnection(
                "jdbc:sqlite:" + dataDir().resolve("examhelper.db").toAbsolutePath());
             var ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (var rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }
}