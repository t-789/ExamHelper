package com.examhelper.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.examhelper.support.StubLlmServer;
import com.examhelper.util.Json;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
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
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 额度口径：真实 usage 进入 user_daily_usage 与看板一致；
 * 单任务预算超限 → PARTIAL 且停止后续调用；剩余不足 → 创建任务 429。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "examhelper.data-dir=target/test-data/quota",
        "examhelper.import-roots=",
        "examhelper.llm.api-key=test-key",
        "examhelper.llm.mock=false",
        "examhelper.llm.max-retries=1",
        "examhelper.auth.enabled=true",
        "examhelper.auth.admin-username=admin",
        "examhelper.auth.admin-password=AdminPass123",
        "examhelper.auth.pbkdf2-iterations=100000",
        "examhelper.auth.csrf-enabled=false",
        "examhelper.quota.enabled=true",
        "examhelper.quota.daily-token-limit=200000",
        "examhelper.quota.task-token-budget=500",
        "examhelper.quota.min-required-tokens=200",
        "examhelper.review.llm-enabled=false",
        "examhelper.review.max-rewrite=0"
})
class QuotaFlowTest {

    private static final String RUN = Long.toString(System.currentTimeMillis() % 1_000_000L);
    private static final String HTML = """
            {"html":"<h2>第一章</h2><article class=\\"topic\\" data-priority=\\"必会\\"><h3>概率的定义</h3><p><span class=\\"badge must\\">必会</span>概率是随机事件发生可能性的度量，取值在 0 与 1 之间 [S1]。</p></article>","memory":"记忆","citations":["S1"]}
            """;

    private static StubLlmServer stub;

    @DynamicPropertySource
    static void llmProperties(DynamicPropertyRegistry registry) throws Exception {
        stub = new StubLlmServer();
        stub.content(HTML).usage(1450, 1408, 5779);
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

    @Test
    void realUsageFeedsQuotaAndTaskBudgetStopsWithPartial() throws Exception {
        String admin = adminCookie();
        String code = issueCode(admin, 1);
        String userCookie = register("quota01", code);
        String userId = me(userCookie).path("id").asText();

        String courseId = createCourse(userCookie, "额度测试课程");
        uploadAndWait(userCookie, courseId);
        String taskId = createTask(userCookie, courseId);

        JsonNode task = awaitTask(userCookie, taskId, "PARTIAL", 90);
        assertEquals("PARTIAL", task.path("task").path("status").asText());

        String tokens = getBody(userCookie, "/api/tasks/" + taskId + "/tokens");
        JsonNode tokenNode = Json.MAPPER.readTree(tokens);
        assertEquals(7229, tokenNode.path("actualTokens").asInt(), "1450 + 5779");
        assertEquals(userId, tokenNode.path("userId").asText(), "看板应带 owner");

        JsonNode quota = Json.MAPPER.readTree(getBody(userCookie, "/api/me/quota"));
        assertEquals(7229, quota.path("usedToday").asLong(), "额度口径与看板一致");
        assertEquals(7229, quota.path("actualTokens").asLong());

        boolean hasUserTrace = false;
        for (JsonNode trace : task.path("traces")) {
            if (userId.equals(trace.path("userId").asText())) {
                hasUserTrace = true;
            }
        }
        assertTrue(hasUserTrace, "agent_trace 应记录 user_id");

        mvc.perform(get("/api/tasks/{id}/guide", taskId).cookie(cookieOf(userCookie)))
                .andExpect(status().isOk());
    }

    @Test
    void insufficientQuotaRejectsTaskCreation() throws Exception {
        String admin = adminCookie();
        String code = issueCode(admin, 1);
        String userCookie = register("quota02", code);
        String userId = me(userCookie).path("id").asText();

        String courseId = createCourse(userCookie, "额度不足课程");
        uploadAndWait(userCookie, courseId);

        mvc.perform(put("/api/admin/users/{id}/budget", userId)
                        .cookie(cookieOf(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"dailyBudgetTokens\":0}"))
                .andExpect(status().isOk());
        // 把全局默认额度压到 1，奖励额度也仅为 1，剩余必然小于最小要求
        mvc.perform(put("/api/admin/users/{id}/budget", userId)
                        .cookie(cookieOf(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"dailyBudgetTokens\":1}"))
                .andExpect(status().isOk());

        MockHttpServletResponse resp = mvc.perform(post("/api/courses/{id}/tasks", courseId)
                        .cookie(cookieOf(userCookie))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"request\":\"整理必考点\"}"))
                .andExpect(status().isTooManyRequests())
                .andReturn().getResponse();
        assertEquals("QUOTA_EXCEEDED",
                Json.MAPPER.readTree(resp.getContentAsString(StandardCharsets.UTF_8))
                        .path("code").asText());
    }

    private String issueCode(String adminCookie, long bonus) throws Exception {
        String body = mvc.perform(post("/api/admin/invites")
                        .cookie(cookieOf(adminCookie))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"count\":1,\"bonusTokens\":" + bonus + ",\"expiresInDays\":30}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return Json.MAPPER.readTree(body).path("codes").path(0).asText();
    }

    private String register(String base, String inviteCode) throws Exception {
        String username = base + "_" + RUN;
        MockHttpServletResponse response = mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"Passw0rd!\","
                                + "\"displayName\":\"额度用户\",\"inviteCode\":\""
                                + inviteCode + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse();
        assertNotNull(response.getCookie("EH_SESSION"));
        return response.getCookie("EH_SESSION").getValue();
    }

    private String adminCookie() throws Exception {
        MockHttpServletResponse response = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"AdminPass123\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse();
        return response.getCookie("EH_SESSION").getValue();
    }

    private String createCourse(String token, String name) throws Exception {
        String body = mvc.perform(post("/api/courses")
                        .cookie(cookieOf(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\",\"type\":\"HARD\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return Json.MAPPER.readTree(body).path("id").asText();
    }

    private void uploadAndWait(String token, String courseId) throws Exception {
        byte[] zip = buildZip();
        mvc.perform(multipart("/api/courses/{id}/upload", courseId)
                        .file(new MockMultipartFile("file", "materials.zip", "application/zip", zip))
                        .cookie(cookieOf(token)))
                .andExpect(status().isOk());
        long deadline = System.currentTimeMillis() + 30000;
        while (System.currentTimeMillis() < deadline) {
            JsonNode node = Json.MAPPER.readTree(getBody(token,
                    "/api/courses/" + courseId + "/import-status"));
            String state = node.path("status").asText();
            if ("DONE".equals(state) || "FAILED".equals(state)) {
                assertEquals("DONE", state, "导入失败: " + node);
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("导入超时");
    }

    private String createTask(String token, String courseId) throws Exception {
        String body = mvc.perform(post("/api/courses/{id}/tasks", courseId)
                        .cookie(cookieOf(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"request\":\"整理必考点\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return Json.MAPPER.readTree(body).path("id").asText();
    }

    private JsonNode awaitTask(String token, String taskId, String expected, int maxSeconds)
            throws Exception {
        long deadline = System.currentTimeMillis() + maxSeconds * 1000L;
        String current = "";
        while (System.currentTimeMillis() < deadline) {
            JsonNode node = Json.MAPPER.readTree(getBody(token, "/api/tasks/" + taskId));
            current = node.path("task").path("status").asText();
            if (expected.equals(current) || "FAILED".equals(current) || "DONE".equals(current)) {
                assertEquals(expected, current, "任务状态不符: " + node);
                return node;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("等待任务超时，当前状态: " + current);
    }

    private String getBody(String token, String path) throws Exception {
        return mvc.perform(get(path).cookie(cookieOf(token)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private JsonNode me(String token) throws Exception {
        return Json.MAPPER.readTree(getBody(token, "/api/auth/me")).path("user");
    }

    private static Cookie cookieOf(String token) {
        return new Cookie("EH_SESSION", token);
    }

    private static byte[] buildZip() throws Exception {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream();
             ZipOutputStream zip = new ZipOutputStream(out)) {
            addDocx(zip, "chap1/第一节.docx", "第一章 随机事件与概率",
                    "定义：概率是随机事件发生可能性的度量，记作 P(A)，取值在 0 与 1 之间。");
            addDocx(zip, "chap2/第二节.docx", "第二章 条件概率",
                    "定义：条件概率描述在事件 B 已发生的条件下事件 A 发生的可能性。");
            return out.toByteArray();
        }
    }

    private static void addDocx(ZipOutputStream zip, String name, String title, String body)
            throws Exception {
        try (XWPFDocument doc = new XWPFDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            doc.createParagraph().createRun().setText(title);
            doc.createParagraph().createRun().setText(body);
            doc.write(out);
            zip.putNextEntry(new ZipEntry(name));
            zip.write(out.toByteArray());
            zip.closeEntry();
        }
    }
}