package com.examhelper.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

/** 关闭 LLM 复核时不得产生任何 Reviewer 调用。 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "examhelper.data-dir=target/test-data/review-disabled",
        "examhelper.import-roots=",
        "examhelper.llm.api-key=test-key",
        "examhelper.llm.mock=false",
        "examhelper.llm.max-retries=1",
        "examhelper.review.llm-enabled=false",
        "examhelper.review.max-rewrite=0",
        "examhelper.auth.enabled=false"
})
class ReviewLlmDisabledTest {

    private static final String GOOD_HTML = """
            {"html":"<h2>第一章</h2><article class=\\"topic\\" data-priority=\\"必会\\"><h3>概率的定义</h3><p><span class=\\"badge must\\">必会</span>概率是随机事件发生可能性的度量，取值在 0 与 1 之间 [S1]。</p></article>","memory":"新版","citations":["S1"]}
            """;

    private static StubLlmServer stub;

    @DynamicPropertySource
    static void llmProperties(DynamicPropertyRegistry registry) throws Exception {
        stub = new StubLlmServer();
        stub.content(GOOD_HTML);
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
    void noLlmReviewWhenDisabled() throws Exception {
        String courseId = createCourse("复核关闭课程");
        uploadAndWait(courseId);
        String taskId = createTask(courseId);
        JsonNode task = awaitTask(taskId, "DONE", 60);

        long reviewers = 0;
        for (JsonNode trace : task.path("traces")) {
            if ("Reviewer".equals(trace.path("agent").asText())) {
                reviewers++;
            }
        }
        assertEquals(0, reviewers, "关闭复核时不应调用 LLM Reviewer");

        JsonNode review = getJson("/api/tasks/" + taskId + "/review");
        assertFalse(review.path("summary").path("llmReviewed").asBoolean(), "不应标记为已复核");
        assertEquals(0, review.path("summary").path("rewritten").asInt(), "警告以外不触发重写");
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