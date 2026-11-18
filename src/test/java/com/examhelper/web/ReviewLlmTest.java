package com.examhelper.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.examhelper.model.Models.TaskEventRow;
import com.examhelper.store.Db;
import com.examhelper.support.StubLlmServer;
import com.examhelper.support.TestIndexFixture;
import com.examhelper.util.Json;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** LLM 复核失败必须降级为事件，不影响任务成功与已生成内容。 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "examhelper.data-dir=target/test-data/review-llm",
        "examhelper.import-roots=",
        "examhelper.llm.api-key=test-key",
        "examhelper.llm.mock=false",
        "examhelper.llm.max-retries=1",
        "examhelper.review.llm-enabled=true",
        "examhelper.review.max-rewrite=0",
        "examhelper.auth.enabled=false"
})
class ReviewLlmTest {

    private static StubLlmServer stub;

    @DynamicPropertySource
    static void llmProperties(DynamicPropertyRegistry registry) throws Exception {
        stub = new StubLlmServer();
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
    void llmReviewFailureFailsTaskWithoutOfflineFallback() throws Exception {
        stub.mode(StubLlmServer.AgentKind.REVIEWER, StubLlmServer.Mode.SERVER_ERROR);

        String courseId = createCourse("复核失败课程");
        uploadAndWait(courseId);
        String taskId = createTask(courseId);
        JsonNode task = awaitTask(taskId, "FAILED", 60);

        assertEquals("FAILED", task.path("task").path("status").asText());
        assertEquals("LLM_UNAVAILABLE", task.path("task").path("errorCode").asText());

        boolean reviewerFailed = false;
        for (JsonNode trace : task.path("traces")) {
            if ("Reviewer".equals(trace.path("agent").asText())
                    && !trace.path("success").asBoolean()) {
                reviewerFailed = true;
            }
        }
        assertTrue(reviewerFailed, "trace 应记录失败的复核调用");
    }

    @Test
    void providerTruncationDuringReviewKeepsModelLimitCode() throws Exception {
        stub.mode(StubLlmServer.AgentKind.REVIEWER, StubLlmServer.Mode.OK);
        stub.requestAware();
        stub.finishReason("stop");
        String courseId = createCourse("复核服务截断课程");
        uploadAndWait(courseId);
        int before = stub.calls();
        java.util.List<String> reasons = new java.util.ArrayList<>(
                java.util.Collections.nCopies(before + 1, "stop"));
        reasons.add("length");
        stub.finishReasonSequence(reasons.toArray(String[]::new));
        String taskId = createTask(courseId);
        JsonNode task = awaitTask(taskId, "FAILED", 30);
        assertEquals("MODEL_OUTPUT_LIMIT", task.path("task").path("errorCode").asText());
        assertEquals(before + 2, stub.calls(), "服务侧截断不得触发相同调用重试");
        assertTrue(db.listTraces(taskId).stream().anyMatch(t -> "Reviewer".equals(t.agent())));
        for (String body : stub.requestBodies().subList(before, stub.requestBodies().size())) {
            JsonNode request = Json.MAPPER.readTree(body);
            assertFalse(request.has("max_tokens"));
            assertFalse(request.has("max_completion_tokens"));
        }
        stub.finishReason("stop");
        mvc.perform(post("/api/tasks/{id}/retry", taskId)).andExpect(status().isOk());
        awaitTask(taskId, "DONE", 30);
    }

    @Test
    void reviewCanCompleteBeyondFormer4096TokenLimit() throws Exception {
        stub.mode(StubLlmServer.AgentKind.REVIEWER, StubLlmServer.Mode.OK);
        stub.requestAware().finishReason("stop").usage(100, 0, 9000);
        String courseId = createCourse("复核取消输出上限课程");
        uploadAndWait(courseId);
        String taskId = createTask(courseId);
        JsonNode task = awaitTask(taskId, "DONE", 30);
        assertEquals("DONE", task.path("task").path("status").asText());
        assertTrue(db.listTraces(taskId).stream().anyMatch(t -> "Reviewer".equals(t.agent())
                && t.completionTokens() == 9000));
        String body = stub.requestBodies(StubLlmServer.AgentKind.REVIEWER).getLast();
        assertFalse(Json.MAPPER.readTree(body).has("max_tokens"));
    }

    private String createCourse(String name) throws Exception {
        String body = mvc.perform(post("/api/courses")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\",\"type\":\"HARD\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return Json.MAPPER.readTree(body).path("id").asText();
    }

    private void uploadAndWait(String courseId) throws Exception {
        byte[] zip = buildZip(buildDocx());
        mvc.perform(multipart("/api/courses/{id}/upload", courseId)
                        .file(new MockMultipartFile("file", "materials.zip", "application/zip", zip)))
                .andExpect(status().isOk());
        long deadline = System.currentTimeMillis() + 30000;
        while (System.currentTimeMillis() < deadline) {
            JsonNode node = getJson("/api/courses/" + courseId + "/import-status");
            String state = node.path("status").asText();
            if ("DONE".equals(state) || "FAILED".equals(state)) {
                assertEquals("DONE", state, "导入失败: " + node);
                TestIndexFixture.markDone(db, courseId);
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("导入超时");
    }

    private String createTask(String courseId) throws Exception {
        String body = mvc.perform(post("/api/courses/{id}/tasks", courseId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"request\":\"整理必考点\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return Json.MAPPER.readTree(body).path("id").asText();
    }

    private JsonNode awaitTask(String taskId, String expected, int maxSeconds) throws Exception {
        long deadline = System.currentTimeMillis() + maxSeconds * 1000L;
        String current = "";
        while (System.currentTimeMillis() < deadline) {
            JsonNode node = getJson("/api/tasks/" + taskId);
            current = node.path("task").path("status").asText();
            if (expected.equals(current) || "FAILED".equals(current)) {
                assertEquals(expected, current, "任务未成功: " + node);
                return node;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("等待任务超时，当前状态: " + current);
    }

    private JsonNode getJson(String path) throws Exception {
        String body = mvc.perform(get(path))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return Json.MAPPER.readTree(body);
    }

    private static byte[] buildDocx() throws Exception {
        try (XWPFDocument doc = new XWPFDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            doc.createParagraph().createRun().setText("第一章 随机事件与概率");
            doc.createParagraph().createRun()
                    .setText("定义：概率是随机事件发生可能性的度量，记作 P(A)，取值在 0 与 1 之间。");
            doc.createParagraph().createRun()
                    .setText("定理：若 A 与 B 互斥，则 P(A∪B)=P(A)+P(B)，这是概率的加法公式。");
            doc.write(out);
            return out.toByteArray();
        }
    }

    private static byte[] buildZip(byte[] docx) throws Exception {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream();
             ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("chap1-概率基础/第一节.docx"));
            zip.write(docx);
            zip.closeEntry();
            return out.toByteArray();
        }
    }
}
