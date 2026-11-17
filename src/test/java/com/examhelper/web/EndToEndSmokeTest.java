package com.examhelper.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
 * 端到端冒烟测试：建课 → 上传 zip → 解析入库 → 离线按章生成 → 指南带出处。
 * 使用自造的 docx，不依赖外部样例资料。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "examhelper.data-dir=target/test-data/e2e",
        "examhelper.import-roots=",
        "examhelper.llm.api-key=test-key",
        "examhelper.llm.mock=false",
        "examhelper.review.llm-enabled=false",
        "examhelper.auth.enabled=false"
})
class EndToEndSmokeTest {

    private static StubLlmServer stub;

    @DynamicPropertySource
    static void llmProperties(DynamicPropertyRegistry registry) throws Exception {
        stub = new StubLlmServer().requestAware();
        registry.add("examhelper.llm.base-url", stub::baseUrl);
    }

    @AfterAll
    static void closeStub() {
        if (stub != null) {
            stub.close();
        }
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    Db db;

    @Test
    void uploadParseGenerateAndCite() throws Exception {
        String courseJson = mvc.perform(post("/api/courses")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"冒烟测试课程\",\"type\":\"HARD\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String courseId = Json.MAPPER.readTree(courseJson).path("id").asText();
        assertTrue(!courseId.isBlank());

        byte[] zip = buildZip(buildDocx());
        mvc.perform(multipart("/api/courses/{id}/upload", courseId)
                        .file(new MockMultipartFile("file", "materials.zip", "application/zip", zip)))
                .andExpect(status().isOk());

        awaitStatus("/api/courses/" + courseId + "/import-status", "DONE", 30);
        mvc.perform(post("/api/courses/{id}/tasks", courseId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"request\":\"整理必考点\"}"))
                .andExpect(status().isBadRequest());
        TestIndexFixture.markDone(db, courseId);

        String stats = mvc.perform(get("/api/courses/{id}/stats", courseId))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode statsNode = Json.MAPPER.readTree(stats);
        assertTrue(statsNode.path("chunks").asInt() > 0, "应解析出片段");
        assertTrue(statsNode.path("baselineTokens").asInt() > 0, "应估算出 token 基线");

        String map = mvc.perform(get("/api/courses/{id}/map", courseId))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(Json.MAPPER.readTree(map).size() > 0, "应生成知识地图章节");

        String taskJson = mvc.perform(post("/api/courses/{id}/tasks", courseId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"request\":\"整理必考点\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String taskId = Json.MAPPER.readTree(taskJson).path("id").asText();

        awaitStatus("/api/tasks/" + taskId, "DONE", 60);

        String guide = mvc.perform(get("/api/tasks/{id}/guide", taskId))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(guide.contains("期末复习指南"), "指南应有标题");
        assertTrue(guide.contains("class=\"src\""), "应包含可点击出处");
        assertTrue(guide.contains("id=\"src-"), "应包含出处索引锚点");
        assertTrue(guide.contains("出处索引"), "应包含出处索引章节");
        assertEquals(-1, guide.indexOf("[S1]"), "[S1] 应被替换为出处链接");
    }

    private void awaitStatus(String path, String expected, int maxSeconds) throws Exception {
        long deadline = System.currentTimeMillis() + maxSeconds * 1000L;
        String status = "";
        while (System.currentTimeMillis() < deadline) {
            String body = mvc.perform(get(path))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            JsonNode node = Json.MAPPER.readTree(body);
            status = path.contains("import-status")
                    ? node.path("status").asText()
                    : node.path("task").path("status").asText();
            if (expected.equals(status) || "FAILED".equals(status)) {
                assertEquals(expected, status, "任务失败: " + body);
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("等待超时，当前状态: " + status);
    }

    private static byte[] buildDocx() throws Exception {
        try (XWPFDocument doc = new XWPFDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            doc.createParagraph().createRun().setText("第一章 随机事件与概率");
            doc.createParagraph().createRun()
                    .setText("定义：概率是随机事件发生可能性的度量，记作 P(A)，取值在 0 与 1 之间。");
            doc.createParagraph().createRun()
                    .setText("定理：若 A 与 B 互斥，则 P(A∪B)=P(A)+P(B)，这是概率的加法公式。");
            doc.createParagraph().createRun()
                    .setText("易错点：互斥不等于独立，独立要求 P(AB)=P(A)P(B)。");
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
            zip.putNextEntry(new ZipEntry("chap1-概率基础/demo.java"));
            zip.write("public class Demo {}".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            return out.toByteArray();
        }
    }
}