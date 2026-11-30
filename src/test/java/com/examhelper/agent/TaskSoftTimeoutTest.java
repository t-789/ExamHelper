package com.examhelper.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.examhelper.model.Models.TaskRow;
import com.examhelper.store.Db;
import com.examhelper.support.StubLlmServer;
import com.examhelper.support.TestIndexFixture;
import com.examhelper.util.Json;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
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
 * 9.3 生成 30 秒软超时真实等待：桩把当前 Writer 章延迟 34 秒，
 * 在章在途时取消；30 秒后仍未终态，章节完成后才 PARTIAL，中间态说明不入库。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "examhelper.data-dir=target/test-data/task-soft-timeout",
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
        "examhelper.write.chapter-concurrency=1"
})
class TaskSoftTimeoutTest {

    private static final long SOFT_WAIT_MS = 31_000;

    private static StubLlmServer stub;

    @DynamicPropertySource
    static void llmProperties(DynamicPropertyRegistry registry) throws Exception {
        stub = new StubLlmServer();
        stub.requestAware().usage(200, 0, 50).delayByKind(StubLlmServer.AgentKind.WRITER, 34_000);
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
    void inFlightWriterChapterKeepsRunningPastThirtySecondsThenTurnsPartial() throws Exception {
        String courseId = createCourse("生成软超时课程");
        uploadAndWait(courseId);
        String taskId = createTask(courseId);
        awaitCondition("Writer 调用必须已在途", 15_000,
                () -> stub.calls(StubLlmServer.AgentKind.WRITER) >= 1 && stub.inFlight() >= 1);

        JsonNode cancel = body(post("/api/tasks/{id}/cancel", taskId));
        assertEquals("ACCEPTED", cancel.path("controlResult").asText(),
                "章节在途时取消必须被受理");
        assertEquals("RUNNING", cancel.path("status").asText());
        long cancelAt = System.currentTimeMillis();

        realWait(cancelAt, SOFT_WAIT_MS);

        TaskRow midTask = db.getTask(taskId);
        assertEquals("RUNNING", midTask.status(), "30 秒后仍未终态");
        Db.TaskControlState midControl = db.taskControlState(taskId);
        assertTrue(midControl.cancelRequested());
        assertNotNull(midControl.cancelRequestedAt());
        assertEquals("USER_STOPPED", midControl.pendingStopReason(), "停止候选只写一次");
        assertNull(midTask.stopReason(), "候选不是最终原因");
        assertEquals(0, db.listSections(taskId).size(), "在途章节尚未落库");
        assertTrue(stub.inFlight() >= 1, "31 秒时 Writer 调用必须仍在途");
        JsonNode midDetail = body(get("/api/tasks/{id}", taskId));
        assertEquals("RUNNING", midDetail.path("task").path("status").asText(),
                "接口必须与 DB 一致");
        assertTrue(midDetail.path("cancelRequested").asBoolean());
        assertTrue(midDetail.path("task").path("stopReason").isNull());
        assertEquals(0L, db.listTaskEvents(taskId).stream()
                .filter(e -> "CANCEL".equals(e.phase())).count(),
                "候选阶段不得提前写入停止事件");

        TaskRow terminal = awaitTerminal(taskId, 60_000);
        assertEquals("PARTIAL", terminal.status(), "章节完成后才形成 PARTIAL");
        assertEquals("USER_STOPPED", terminal.stopReason());
        assertNull(terminal.error());
        assertEquals(1, db.listSections(taskId).size(), "已生成章节必须保留");
        assertEquals(1, db.listTraces(taskId).size(), "只发生一次实际 Writer 调用");
        assertEquals(1L, db.listTaskEvents(taskId).stream()
                .filter(e -> "CANCEL".equals(e.phase())).count(), "停止事件只能有一条");
        assertEquals(1, stub.calls(StubLlmServer.AgentKind.WRITER),
                "停止候选后不得再发起新的 Writer 调用");

        JsonNode finalDetail = body(get("/api/tasks/{id}", taskId));
        assertEquals("PARTIAL", finalDetail.path("task").path("status").asText());
        assertEquals("USER_STOPPED", finalDetail.path("task").path("stopReason").asText());
        assertEquals(1, finalDetail.path("sections").size());
        String planWarnings = finalDetail.path("warnings").toString();
        assertFalse(planWarnings.contains("已受理"), "软超时中间态说明不得写入计划");
        assertFalse(planWarnings.contains("等待当前章节"), "软超时中间态说明不得入库");
        assertTrue(planWarnings.contains("用户已停止生成"), "只保留真实停止原因");
        for (var event : db.listTaskEvents(taskId)) {
            assertFalse(event.message() != null && event.message().contains("已受理"));
            assertFalse(event.message() != null && event.message().contains("等待当前章节"));
        }
        MvcResult guide = mvc.perform(get("/api/tasks/{id}/guide", taskId))
                .andReturn();
        assertEquals(200, guide.getResponse().getStatus(), "部分完成仍可下载已生成指南");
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

    private TaskRow awaitTerminal(String taskId, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        TaskRow last = null;
        while (System.currentTimeMillis() < deadline) {
            last = db.getTask(taskId);
            if (last != null && !"RUNNING".equals(last.status())
                    && !"PENDING".equals(last.status())) {
                return last;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("生成任务未在等待时间内终态，最后状态: "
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

    private String createTask(String courseId) throws Exception {
        String body = mvc.perform(post("/api/courses/{id}/tasks", courseId)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"request\":\"整理必考点\"}"))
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
                TestIndexFixture.markDone(db, courseId);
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