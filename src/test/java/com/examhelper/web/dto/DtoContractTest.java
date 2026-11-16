package com.examhelper.web.dto;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.model.DomainEnums.ControlResult;
import com.examhelper.model.DomainEnums.IndexPhase;
import com.examhelper.model.DomainEnums.IndexStatus;
import com.examhelper.model.DomainEnums.SnapshotStatus;
import com.examhelper.model.DomainEnums.UploadSessionStatus;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.DocumentStorageInfo;
import com.examhelper.util.Json;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import org.junit.jupiter.api.Test;

/** DTO 契约：旧字段保留、内部存储键不外泄、枚举与可空原因按预期序列化。 */
class DtoContractTest {

    @Test
    void documentViewKeepsLegacyFieldsAndHidesStorageKeys() {
        DocumentRow row = new DocumentRow("d1", "c1", "chap1/a.pptx", "pptx", "LECTURE",
                10, 1000, 900, 0, "", "ERROR", 630, 2, 1);
        DocumentView view = DocumentView.from(row, new DocumentStorageInfo("retry/key", 2, "ij-1"));
        JsonNode node = Json.MAPPER.valueToTree(view);

        assertEquals("d1", node.path("id").asText());
        assertEquals("c1", node.path("courseId").asText());
        assertEquals("chap1/a.pptx", node.path("relPath").asText());
        assertEquals(10, node.path("pages").asInt());
        assertEquals(630, node.path("estTokens").asInt());
        assertEquals(2, node.path("headerFooterLines").asInt());
        assertEquals(1, node.path("duplicatePages").asInt());

        assertTrue(node.path("retryable").asBoolean());
        assertEquals(2, node.path("retryCount").asInt());
        assertTrue(node.path("retryStatus").isNull(), "没有重试记录时状态为空");
        assertTrue(node.path("lastRetryError").isNull());

        assertFalse(node.has("retrySourceKey"), "内部存储键不得出现在 DTO");
        assertFalse(node.has("importJobId"), "导入任务标识不进入文档视图");
        assertFalse(node.path("relPath").asText().startsWith("/"), "不得暴露绝对路径");
    }

    @Test
    void errorWithoutRetainedSourceIsNotRetryable() {
        DocumentRow row = new DocumentRow("d2", "c1", "b.pptx", "pptx", "LECTURE",
                0, 0, 0, 0, "解析失败", "ERROR", 0, 0, 0);
        DocumentView view = DocumentView.from(row, new DocumentStorageInfo(null, 0, null));

        assertFalse(view.retryable(), "历史 ERROR 文档没有来源键，不可重试");
        assertEquals(0, view.retryCount());
    }

    @Test
    void indexStatusSerializesEnumsAndNullableStopReason() {
        IndexStatusResponse response = new IndexStatusResponse(
                "j1", "r1", IndexStatus.INTERRUPTED, IndexPhase.CHUNK_INDEX, "llm",
                1000, 0, 500, 20, 8, 4, 0, 0, 2, 3, List.of("chap1/a.pptx"),
                10, 2, 0, false, false, null,
                2, 0, 0, 0, true, 5, 1000, SnapshotStatus.SAVED, null, false, null);
        JsonNode node = Json.MAPPER.valueToTree(response);

        assertEquals("INTERRUPTED", node.path("status").asText());
        assertEquals("CHUNK_INDEX", node.path("phase").asText());
        assertEquals("SAVED", node.path("snapshotStatus").asText());
        assertTrue(node.path("stopReason").isNull());
        assertEquals(1, node.path("currentFiles").size());
        assertEquals(20, node.path("total").asInt());
        assertEquals(4, node.path("runProcessed").asInt());
        assertFalse(node.path("stopAccepted").asBoolean());
        assertTrue(node.path("controlResult").isNull(), "非停止查询不携带控制结果");

        // 批次 1 既有字段只增不改；本轮新增字段不得替换或重命名旧字段。
        assertHasAll(node, List.of("jobId", "runId", "status", "phase", "mode", "startedAt",
                "finishedAt", "elapsedMs", "total", "processed", "runProcessed", "skipped",
                "failed", "batchIndex", "batchCount", "currentFiles", "promptTokens",
                "completionTokens", "mapVersion", "mapComplete", "stopRequested", "stopReason",
                "lastError"));
        assertHasAll(node, List.of("totalFiles", "processedFiles", "failedFiles",
                "currentFileOverflow", "fileProgressAvailable", "snapshotRevision",
                "snapshotSavedAt", "snapshotStatus", "stopAccepted", "controlResult"));
    }

    @Test
    void cancelAndCompleteResponsesKeepLegacyFieldNames() {
        TaskCancelResponse cancel = new TaskCancelResponse("t1", true, ControlResult.ACCEPTED,
                "RUNNING", null, null, "已受理停止请求");
        JsonNode cancelNode = Json.MAPPER.valueToTree(cancel);
        assertHasAll(cancelNode, List.of("taskId", "cancelAccepted", "controlResult", "status",
                "stopReason", "error", "message"));

        CompleteUploadResponse complete = new CompleteUploadResponse("u1",
                UploadSessionStatus.COMPLETED, "ij1", "sha", true);
        JsonNode completeNode = Json.MAPPER.valueToTree(complete);
        assertHasAll(completeNode, List.of("uploadId", "status", "importJobId",
                "archiveSha256", "duplicate"));
    }

    private static void assertHasAll(JsonNode node, List<String> fields) {
        for (String field : fields) {
            assertTrue(node.has(field), "响应字段不得移除或改名: " + field);
        }
    }
}