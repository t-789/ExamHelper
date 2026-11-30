package com.examhelper.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.examhelper.store.Db;
import com.examhelper.support.StubLlmServer;
import com.examhelper.support.TestIndexFixture;
import com.examhelper.util.Json;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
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

/**
 * Reviewer 打回链路：首版带未映射槽位 → 规则致命 → LLM 复核 → 重写一次
 * → 重写结果只做规则质检 → 任务 DONE，首次问题标记 resolved。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "examhelper.data-dir=target/test-data/review-rewrite",
        "examhelper.import-roots=",
        "examhelper.llm.api-key=test-key",
        "examhelper.llm.mock=false",
        "examhelper.llm.max-retries=1",
        "examhelper.review.llm-enabled=true",
        "examhelper.review.max-rewrite=1",
        "examhelper.review.context-chars=400",
        "examhelper.review.async=false",
        "examhelper.write.chapter-concurrency=1",
        "examhelper.auth.enabled=false"
})
class ReviewRewriteTest {

    private static final String BAD_HTML = """
            {"html":"<h2>第一章</h2><article class=\\"topic\\"><h3>知识点</h3><p><span class=\\"badge must\\">必会</span>概率定义 [S9]</p></article>","memory":"旧版","citations":["S9"]}
            """;
    private static final String EMPTY_REVIEW = """
            {"findings":[]}
            """;
    private static final String GOOD_HTML = """
            {"html":"<h2>第一章</h2><article class=\\"topic\\" data-priority=\\"必会\\"><h3>概率的定义</h3><p><span class=\\"badge must\\">必会</span>概率是随机事件发生可能性的度量，取值在 0 与 1 之间 [S1]。</p></article>","memory":"新版","citations":["S1"]}
            """;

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
    void fatalCitationTriggersSingleRewriteAndTaskStaysDone() throws Exception {
        stub.contentSequence(BAD_HTML, EMPTY_REVIEW, GOOD_HTML);

        String courseId = createCourse("质检重写课程");
        uploadAndWait(courseId);
        String taskId = createTask(courseId);

        JsonNode task = awaitTask(taskId, "DONE", 60);
        assertEquals("DONE", task.path("task").path("status").asText());

        JsonNode review = getJson("/api/tasks/" + taskId + "/review");
        assertEquals(1, review.path("summary").path("rewritten").asInt(), "应打回一次");
        assertTrue(review.path("summary").path("llmReviewed").asBoolean(), "应执行过 LLM 复核");
        assertEquals(0, review.path("summary").path("fatal").asInt(), "重写后致命项应已解决");

        JsonNode r1 = findFinding(review, "R1");
        assertNotNull(r1, "首次 R1 应保留为历史记录");
        assertEquals(1, r1.path("resolved").asInt(), "R1 在重写后消失，应标记 resolved");
        assertEquals("RULE", r1.path("source").asText());

        assertEquals(2, countAgent(task, "Writer"), "首版 + 一次重写");
        assertEquals(1, countAgent(task, "Reviewer"), "重写后不重跑 LLM 复核");

        assertTrue(stub.requestBodies().stream().anyMatch(b -> b.contains("质检员")),
                "应有一次 LLM 复核请求");
        String rewriteBody = stub.requestBodies().get(2);
        assertTrue(rewriteBody.contains("修正要求"), "重写请求应只追加修正要求");
        assertTrue(rewriteBody.contains("R1"), "重写请求应包含致命问题清单");
        assertFalse(rewriteBody.contains("已生成章节的结构化记忆"),
                "重写不得重发其他章节材料");
    }

    @Test
    void rewriteLimitIsTaskLevelAcrossChapters() throws Exception {
        stub.contentSequence(BAD_HTML, EMPTY_REVIEW, GOOD_HTML, BAD_HTML, EMPTY_REVIEW);

        String courseId = createCourse("跨章重写上限课程");
        uploadTwoChaptersAndWait(courseId);
        String taskId = createTask(courseId);

        JsonNode task = awaitTask(taskId, "DONE", 90);

        assertEquals(3, countAgent(task, "Writer"), "首章首版+一次重写，第二章不再重写");
        assertEquals(2, countAgent(task, "Reviewer"), "每章一次 LLM 复核");
        assertEquals(1, db.getTaskRewriteCount(taskId), "重写上限是任务级累计，不是每章一次");
        assertEquals(2, task.path("sections").size(), "两章都应落库");
    }

    private JsonNode findFinding(JsonNode review, String rule) {
        for (JsonNode f : review.path("findings")) {
            if (rule.equals(f.path("rule").asText())) {
                return f;
            }
        }
        return null;
    }

    private long countAgent(JsonNode task, String agent) {
        long count = 0;
        for (JsonNode trace : task.path("traces")) {
            if (agent.equals(trace.path("agent").asText())) {
                count++;
            }
        }
        return count;
    }

    private String createCourse(String name) throws Exception {
        String body = mvc.perform(post("/api/courses")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\",\"type\":\"HARD\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return Json.MAPPER.readTree(body).path("id").asText();
    }

    private void uploadTwoChaptersAndWait(String courseId) throws Exception {
        byte[] zip = buildTwoChapterZip();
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
        return buildChapterDocx("第一章 随机事件与概率",
                "定义：概率是随机事件发生可能性的度量，记作 P(A)，取值在 0 与 1 之间。",
                "定理：若 A 与 B 互斥，则 P(A∪B)=P(A)+P(B)，这是概率的加法公式。",
                "易错点：互斥不等于独立，独立要求 P(AB)=P(A)P(B)。");
    }

    private static byte[] buildChapterDocx(String title, String line1, String line2, String line3)
            throws Exception {
        try (XWPFDocument doc = new XWPFDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            doc.createParagraph().createRun().setText(title);
            doc.createParagraph().createRun().setText(line1);
            doc.createParagraph().createRun().setText(line2);
            doc.createParagraph().createRun().setText(line3);
            doc.write(out);
            return out.toByteArray();
        }
    }

    private static byte[] buildTwoChapterZip() throws Exception {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream();
             ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("chap1/第一节.docx"));
            zip.write(buildDocx());
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("chap2/第一节.docx"));
            zip.write(buildChapterDocx("第二章 条件概率与独立性",
                    "定义：在事件 B 发生的条件下，事件 A 发生的概率记作 P(A|B)。",
                    "乘法公式：P(AB)=P(B)P(A|B)，用于计算两个事件同时发生的概率。",
                    "独立性：若 P(AB)=P(A)P(B)，则称事件 A 与 B 相互独立。"));
            zip.closeEntry();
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