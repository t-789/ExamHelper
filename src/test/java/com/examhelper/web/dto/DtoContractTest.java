package com.examhelper.web.dto;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.model.DomainEnums.AnswerOrigin;
import com.examhelper.model.DomainEnums.BankCategory;
import com.examhelper.model.DomainEnums.ControlResult;
import com.examhelper.model.DomainEnums.IndexPhase;
import com.examhelper.model.DomainEnums.IndexStatus;
import com.examhelper.model.DomainEnums.PracticeMatchType;
import com.examhelper.model.DomainEnums.PracticeMode;
import com.examhelper.model.DomainEnums.PracticeProcessing;
import com.examhelper.model.DomainEnums.PracticeSourceKind;
import com.examhelper.model.DomainEnums.SnapshotStatus;
import com.examhelper.model.DomainEnums.StopReason;
import com.examhelper.model.DomainEnums.UploadSessionStatus;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.DocumentStorageInfo;
import com.examhelper.model.Models.PracticeRequirement;
import com.examhelper.model.Models.ServerDailyQuota;
import com.examhelper.model.Models.TaskRow;
import com.examhelper.model.Models.UserDailyQuota;
import com.examhelper.model.Models.WriterPractice;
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

    @Test
    void practiceRequirementsPreserveLongAndNullableSemantics() {
        PracticeRequirement exact = PracticeRequirement.exact(60);
        PracticeRequirement atLeast = PracticeRequirement.atLeast(Long.MAX_VALUE);
        PracticeRequirement atMost = PracticeRequirement.atMost(12);

        assertEquals(PracticeMode.EXACT, exact.mode());
        assertEquals(60, exact.target());
        assertEquals(60, exact.minimum());
        assertEquals(Long.MAX_VALUE, atLeast.minimum());
        assertNull(atLeast.target());
        assertEquals(12, atMost.userMaximum());
        assertEquals(0, atMost.minimum());
        assertThrows(IllegalArgumentException.class, () -> PracticeRequirement.exact(-1));
        assertThrows(IllegalArgumentException.class,
                () -> new PracticeRequirement(PracticeMode.AT_MOST, null, 1, 4L));
    }

    @Test
    void writerPracticeSeparatesBankSelfAndAnswerOrigin() {
        WriterPractice bank = new WriterPractice("题干", "答案", "解析",
                PracticeSourceKind.BANK, BankCategory.EXAM, PracticeProcessing.ORIGINAL,
                AnswerOrigin.SOURCE, List.of("P1"), List.of(), "题干");
        WriterPractice self = new WriterPractice("自编题", "答案", "解析",
                PracticeSourceKind.SELF, null, null, AnswerOrigin.MODEL_DERIVED,
                List.of(), List.of("S1"), "自编题");

        assertEquals("P1", bank.pSlots().get(0));
        assertEquals(BankCategory.EXAM, bank.bankCategory());
        assertEquals(AnswerOrigin.MODEL_DERIVED, self.answerOrigin());
        WriterPractice invalidBank = new WriterPractice("题", "答", "解",
                PracticeSourceKind.BANK, BankCategory.EXAM, PracticeProcessing.ORIGINAL,
                AnswerOrigin.SOURCE, List.of(), List.of(), "题");
        WriterPractice invalidSelf = new WriterPractice("题", "答", "解",
                PracticeSourceKind.SELF, BankCategory.EXAM, null, AnswerOrigin.MODEL_DERIVED,
                List.of(), List.of(), "题");
        assertTrue(invalidBank.pSlots().isEmpty());
        assertEquals(BankCategory.EXAM, invalidSelf.bankCategory());
    }

    @Test
    void taskAndQuotaDtosExposeTerminalFieldsAndLargeNumbers() {
        TaskRow failed = new TaskRow("t1", "c1", "整理", "FAILED", "模型不可用", 0, null,
                1, 2, null, "standard", true, null, 10, null, "LLM_UNAVAILABLE");
        TaskRow legacy = new TaskRow("t2", "c1", "整理", "DONE", null, 0, null,
                1, 2, null, "standard", false, null, 0, null);
        QuotaView quota = new QuotaView(new UserDailyQuota(200000, 120, 199880, "2026-11-17"),
                new ServerDailyQuota(Long.MAX_VALUE, 120, Long.MAX_VALUE - 120, "2026-11-17"));
        ChapterPracticeView chapter = new ChapterPracticeView(PracticeMode.EXACT, 60L, 60, null,
                List.of(new PracticeCandidateView("P1", "u1", "f1", PracticeMatchType.CHAPTER_NUMBER,
                        List.of("3"), false)));

        assertEquals("LLM_UNAVAILABLE", failed.errorCode());
        assertNull(legacy.errorCode());
        assertEquals(Long.MAX_VALUE, Json.MAPPER.valueToTree(quota).path("server")
                .path("dailyLimit").asLong());
        assertEquals(60, Json.MAPPER.valueToTree(chapter).path("target").asLong());
        assertEquals("P1", Json.MAPPER.valueToTree(chapter).path("candidates").path(0)
                .path("slot").asText());
        assertTrue(StopReason.USER_STOPPED.allowedForNewWrite());
        assertTrue(StopReason.QUOTA_EXHAUSTED.allowedForNewWrite());
        assertTrue(StopReason.SERVER_QUOTA_EXHAUSTED.allowedForNewWrite());
        assertFalse(StopReason.BUDGET_EXHAUSTED.allowedForNewWrite());
    }

    private static void assertHasAll(JsonNode node, List<String> fields) {
        for (String field : fields) {
            assertTrue(node.has(field), "响应字段不得移除或改名: " + field);
        }
    }
}