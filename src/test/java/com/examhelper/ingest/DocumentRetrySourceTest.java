package com.examhelper.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.DocumentStorageInfo;
import com.examhelper.util.Json;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;

/** 7.1：整包与分片合并两条路径只留存 ERROR 原始字节，且 DTO 不泄露内部来源。 */
class DocumentRetrySourceTest extends UploadTestSupport {

    private static final Pattern SOURCE_KEY = Pattern.compile(
            "import-sources/[0-9a-f]{12}/[0-9a-f]{12}");
    private static final byte[] BROKEN_BYTES = new byte[]{9, 8, 7, 6, 5, 4, 3, 2, 1};

    @Test
    void wholeZipRetainsOnlyErrorSources() throws Exception {
        String cookie = newUserCookie("sz");
        String courseId = createCourse(cookie, "来源留存整包-" + System.nanoTime());
        byte[] zip = materialsZip();

        JsonNodeResult uploaded = uploadLiteralZip(cookie, courseId, "materials.zip", zip);
        assertEquals(200, uploaded.status(), uploaded.body());
        awaitImportDone(cookie, courseId);

        Map<String, DocumentRow> docs = byPath(courseId);
        DocumentRow good = docs.get("课件/正常.docx");
        DocumentRow lowText = docs.get("课件/空页.docx");
        DocumentRow broken = docs.get("课件/损坏.docx");
        DocumentRow skipped = docs.get("课件/源码.java");
        DocumentRow binary = docs.get("说明.bin");
        assertNotNull(good);
        assertNotNull(lowText);
        assertNotNull(broken);
        assertNotNull(skipped);
        assertNotNull(binary);
        assertEquals("OK", good.status());
        assertEquals("LOW_TEXT", lowText.status());
        assertEquals("ERROR", broken.status());
        assertEquals("SKIPPED", skipped.status());
        assertEquals("SKIPPED", binary.status());

        DocumentStorageInfo brokenInfo = db.documentStorageInfo(broken.id());
        assertNotNull(brokenInfo);
        assertNotNull(brokenInfo.importJobId(), "本次导入的文档应记录 import_job_id");
        assertNotNull(brokenInfo.retrySourceKey(), "ERROR 文件应保留原始来源");
        assertTrue(SOURCE_KEY.matcher(brokenInfo.retrySourceKey()).matches(),
                "来源键只由随机任务号与文档号组成: " + brokenInfo.retrySourceKey());
        Path retained = dataDir().resolve(brokenInfo.retrySourceKey());
        assertTrue(Files.isRegularFile(retained), "来源文件应真实落盘");
        assertTrue(java.util.Arrays.equals(BROKEN_BYTES, Files.readAllBytes(retained)),
                "留存字节必须等于原失败文件");

        Path jobDir = dataDir().resolve("import-sources").resolve(brokenInfo.importJobId());
        try (var stream = Files.walk(jobDir)) {
            assertEquals(1, stream.filter(Files::isRegularFile).count(),
                    "本次导入只应为 ERROR 文件留存一份来源");
        }

        for (DocumentRow row : List.of(good, lowText, skipped, binary)) {
            DocumentStorageInfo info = db.documentStorageInfo(row.id());
            assertNull(info.retrySourceKey(), row.relPath() + " 不应留存来源");
            assertEquals(brokenInfo.importJobId(), info.importJobId(),
                    "本次导入的所有文档都应记录同一 import_job_id");
        }

        String body = documentsBody(cookie, courseId);
        JsonNode errorView = findView(body, broken.id());
        assertTrue(errorView.path("retryable").asBoolean(), "ERROR 且有来源应可重试");
        assertTrue(errorView.path("retryStatus").isNull());
        assertEquals(0, errorView.path("retryCount").asInt());
        assertTrue(errorView.path("lastRetryError").isNull());
        assertTrue(errorView.path("retryHint").isNull());

        for (DocumentRow row : List.of(good, lowText, skipped, binary)) {
            JsonNode view = findView(body, row.id());
            assertFalse(view.path("retryable").asBoolean(), row.relPath() + " 不可重试");
            assertFalse(body.contains("retrySourceKey"), "API 不得返回内部来源键");
            assertFalse(body.contains("importJobId"), "API 不得返回导入任务标识");
            assertFalse(body.contains("import-sources"), "API 不得返回来源存储路径");
            assertFalse(body.contains(dataDir().toAbsolutePath().toString()),
                    "API 不得返回服务器绝对路径");
        }

        String historyId = Json.id();
        db.insertDocument(new DocumentRow(historyId, courseId, "历史/旧失败.pptx", "pptx",
                "LECTURE", 0, 0, 0, 0, "解析失败: 历史原因", "ERROR", 0, 0, 0), "err-history");
        db.updateDocumentImportSource(historyId, null, null);
        JsonNode history = findView(documentsBody(cookie, courseId), historyId);
        assertFalse(history.path("retryable").asBoolean(), "v5 前历史 ERROR 不可重试");
        assertEquals("原始文件未保留，请重新上传 zip", history.path("retryHint").asText());
        assertTrue(history.path("lastRetryError").isNull(),
                "历史失败原因仍保留在 skipReason，lastRetryError 只表示重试错误");
    }

    @Test
    void chunkedMergeImportAlsoRetainsErrorSources() throws Exception {
        String cookie = newUserCookie("sc");
        String courseId = createCourse(cookie, "来源留存分片-" + System.nanoTime());
        byte[] zip = materialsZip();

        String uploadId = createSession(cookie, courseId, "materials.zip", zip.length,
                MIB, 1).text("uploadId");
        putAllChunks(cookie, courseId, uploadId, zip, MIB);
        JsonNodeResult completed = complete(cookie, courseId, uploadId);
        assertEquals(200, completed.status(), completed.body());
        assertEquals("COMPLETED", completed.text("status"));
        awaitImportDone(cookie, courseId);

        DocumentRow broken = byPath(courseId).get("课件/损坏.docx");
        assertNotNull(broken);
        assertEquals("ERROR", broken.status());
        DocumentStorageInfo info = db.documentStorageInfo(broken.id());
        assertNotNull(info.importJobId());
        assertNotNull(info.retrySourceKey());
        Path retained = dataDir().resolve(info.retrySourceKey());
        assertTrue(Files.isRegularFile(retained));
        assertTrue(java.util.Arrays.equals(BROKEN_BYTES, Files.readAllBytes(retained)));

        JsonNode view = findView(documentsBody(cookie, courseId), broken.id());
        assertTrue(view.path("retryable").asBoolean(), "分片合并路径的 ERROR 也应可重试");
    }

    private byte[] materialsZip() throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("课件/正常.docx",
                docx("第一章 随机事件与概率", "定义：概率是随机事件发生可能性的度量。"));
        entries.put("课件/空页.docx", docx());
        entries.put("课件/损坏.docx", BROKEN_BYTES);
        entries.put("课件/源码.java", "public class Demo {}".getBytes(StandardCharsets.UTF_8));
        entries.put("说明.bin", new byte[]{1, 2, 3});
        return zip(entries);
    }

    private Map<String, DocumentRow> byPath(String courseId) {
        Map<String, DocumentRow> map = new LinkedHashMap<>();
        for (DocumentRow doc : db.listDocuments(courseId)) {
            map.put(doc.relPath(), doc);
        }
        return map;
    }

    private String documentsBody(String cookie, String courseId) throws Exception {
        MvcResult result = mvc.perform(get("/api/courses/{c}/documents", courseId)
                        .cookie(cookieOf(cookie)))
                .andReturn();
        assertEquals(200, result.getResponse().getStatus());
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private static JsonNode findView(String body, String documentId) throws Exception {
        for (JsonNode node : Json.MAPPER.readTree(body)) {
            if (documentId.equals(node.path("id").asText())) {
                return node;
            }
        }
        throw new AssertionError("未在文档清单中找到 " + documentId);
    }
}