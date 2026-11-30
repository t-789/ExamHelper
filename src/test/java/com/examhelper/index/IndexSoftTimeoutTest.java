package com.examhelper.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.examhelper.model.Models.IndexJobRow;
import com.examhelper.model.Models.IndexRunRow;
import com.examhelper.store.Db;
import com.examhelper.support.StubLlmServer;
import com.examhelper.util.Json;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 9.3 索引 30 秒软超时真实等待：桩把当前 Indexer 批延迟 34 秒，
 * 在批在途时中断；30 秒后仍未终态，调用完成后才 PARTIAL。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "examhelper.data-dir=target/test-data/index-soft-timeout",
        "examhelper.import-roots=",
        "examhelper.llm.api-key=test-key",
        "examhelper.llm.mock=false",
        "examhelper.llm.max-retries=1",
        "examhelper.llm.timeout-seconds=180",
        "examhelper.auth.enabled=false",
        "examhelper.quota.enabled=false",
        "examhelper.review.llm-enabled=false",
        "examhelper.review.max-rewrite=0",
        "examhelper.index.batch-size=1",
        "examhelper.index.batch-concurrency=1",
        "examhelper.index.concurrency=3"
})
class IndexSoftTimeoutTest {

    private static final long SOFT_WAIT_MS = 31_000;

    private static StubLlmServer stub;

    @DynamicPropertySource
    static void llmProperties(DynamicPropertyRegistry registry) throws Exception {
        stub = new StubLlmServer();
        stub.requestAware().usage(100, 0, 20).delayByKind(StubLlmServer.AgentKind.INDEXER, 34_000);
        registry.add("examhelper.llm.base-url", stub::baseUrl);
    }

    @AfterAll
    static void close() {
        if (stub != null) {
            stub.close();
        }
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    Db db;

    @Test
    void inFlightBatchKeepsRunningPastThirtySecondsThenTurnsPartial() throws Exception {
        String courseId = createCourse("索引软超时课程");
        uploadAndWait(courseId);
        assertTrue(db.listChunks(courseId).size() >= 1, "上传后必须至少有一个片段");

        mvc.perform(post("/api/courses/{id}/index", courseId))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .status().isOk());
        awaitCondition("Indexer 调用必须已在途", 10_000,
                () -> stub.calls(StubLlmServer.AgentKind.INDEXER) >= 1 && stub.inFlight() >= 1);

        JsonNode cancel = body(post("/api/courses/{id}/index/cancel", courseId));
        assertEquals("ACCEPTED", cancel.path("controlResult").asText(),
                "批在途时中断必须被受理");
        long cancelAt = System.currentTimeMillis();

        realWait(cancelAt, SOFT_WAIT_MS);

        IndexJobRow midJob = db.currentIndexJob(courseId);
        assertNotNull(midJob);
        assertEquals("RUNNING", midJob.status(), "30 秒后仍未终态");
        IndexRunRow midRun = db.getIndexRun(midJob.currentRunId());
        assertEquals("RUNNING", midRun.status());
        assertEquals("USER_STOPPED", midRun.pendingStopReason(), "停止候选只写一次");
        assertNull(midRun.stopReason(), "候选不是最终原因");
        assertTrue(stub.inFlight() >= 1, "31 秒时 LLM 批调用必须仍在途");
        JsonNode midStatus = body(get("/api/courses/{id}/index-status", courseId));
        assertEquals("RUNNING", midStatus.path("status").asText(), "接口必须与 DB 一致");
        assertTrue(midStatus.path("stopRequested").asBoolean());
        assertTrue(midStatus.path("stopReason").isNull());
        assertEquals(1, pendingRunCount(midJob.jobId()), "停止候选只允许一条");
        assertEquals(1, runCount(midJob.jobId()), "不得创建第二条 run");

        IndexJobRow terminal = awaitTerminal(courseId, 60_000);
        assertEquals("PARTIAL", terminal.status(), "调用完成后才形成 PARTIAL");
        assertEquals("USER_STOPPED", terminal.stopReason());
        assertEquals("STOPPED", terminal.phase());
        assertFalse(terminal.mapComplete(), "停止形成的 PARTIAL 不得标记地图完整");
        assertTrue(terminal.totalChunks() >= 1);
        assertEquals(1, terminal.processedChunks(), "已完成批次的片段必须保留");
        assertTrue(terminal.processedChunks() <= terminal.totalChunks());
        assertTrue(terminal.snapshotRevision() > 0, "批次完成快照必须落库");
        IndexRunRow terminalRun = db.getIndexRun(terminal.currentRunId());
        assertEquals("PARTIAL", terminalRun.status());
        assertEquals("USER_STOPPED", terminalRun.stopReason());
        assertEquals(1, pendingRunCount(terminal.jobId()), "终态后候选仍是同一条");
        assertEquals(1, runCount(terminal.jobId()));

        JsonNode finalStatus = body(get("/api/courses/{id}/index-status", courseId));
        assertEquals("PARTIAL", finalStatus.path("status").asText());
        assertEquals("USER_STOPPED", finalStatus.path("stopReason").asText());
        assertEquals(terminal.processedChunks(), finalStatus.path("processed").asInt());
        assertEquals(terminal.jobId(), finalStatus.path("jobId").asText());
        assertFalse(stub.calls(StubLlmServer.AgentKind.INDEXER) > 1,
                "停止候选后不得再发起新的 Indexer 调用");
    }

    private void realWait(long since, long millis) throws InterruptedException {
        long deadline = since + millis;
        while (System.currentTimeMillis() < deadline) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining > 0) {
                Thread.sleep(Math.min(remaining, 500));
            }
        }
    }

    private int pendingRunCount(String jobId) throws Exception {
        return Integer.parseInt(IndexTestSupport.queryString(dataDir(),
                "SELECT COUNT(*) FROM index_run WHERE job_id='" + jobId
                        + "' AND pending_stop_reason IS NOT NULL"));
    }

    private int runCount(String jobId) throws Exception {
        return Integer.parseInt(IndexTestSupport.queryString(dataDir(),
                "SELECT COUNT(*) FROM index_run WHERE job_id='" + jobId + "'"));
    }

    private Path dataDir() {
        return Path.of("target/test-data/index-soft-timeout");
    }

    private IndexJobRow awaitTerminal(String courseId, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        IndexJobRow last = null;
        while (System.currentTimeMillis() < deadline) {
            last = db.currentIndexJob(courseId);
            if (last != null && !"RUNNING".equals(last.status())) {
                return last;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("索引未在等待时间内终态，最后状态: "
                + (last == null ? "null" : last.status()));
    }

    private static void awaitCondition(String message, long timeoutMs,
                                       java.util.function.BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(message);
            }
        }
        throw new AssertionError(message);
    }

    private JsonNode body(org.springframework.test.web.servlet.request
                                  .MockHttpServletRequestBuilder builder) throws Exception {
        MvcResult result = mvc.perform(builder).andReturn();
        assertEquals(200, result.getResponse().getStatus());
        return Json.MAPPER.readTree(result.getResponse()
                .getContentAsString(StandardCharsets.UTF_8));
    }

    private String createCourse(String name) throws Exception {
        String body = mvc.perform(post("/api/courses")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\",\"type\":\"HARD\"}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return Json.MAPPER.readTree(body).path("id").asText();
    }

    private void uploadAndWait(String courseId) throws Exception {
        byte[] zip = zip(Map.of("课件/第一章.docx", docx("第一章 概率基础",
                "定义：概率是随机事件发生可能性的度量，取值在 0 与 1 之间。",
                "定理：互斥事件满足 P(A∪B)=P(A)+P(B)。")));
        assertEquals(200, mvc.perform(multipart("/api/courses/{id}/upload", courseId)
                        .file(new MockMultipartFile("file", "materials.zip",
                                "application/zip", zip)))
                .andReturn().getResponse().getStatus());
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            JsonNode state = body(get("/api/courses/{id}/import-status", courseId));
            String status = state.path("status").asText();
            if ("DONE".equals(status)) {
                return;
            }
            assertEquals(false, "FAILED".equals(status), "导入失败: " + state);
            Thread.sleep(100);
        }
        throw new AssertionError("等待导入完成超时");
    }

    private static byte[] zip(Map<String, byte[]> entries) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }
        return out.toByteArray();
    }

    private static byte[] docx(String... paragraphs) throws Exception {
        try (XWPFDocument document = new XWPFDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (String paragraph : paragraphs) {
                document.createParagraph().createRun().setText(paragraph);
            }
            document.write(out);
            return out.toByteArray();
        }
    }
}