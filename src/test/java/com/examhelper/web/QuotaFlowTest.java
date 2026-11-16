package com.examhelper.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.examhelper.model.Models.IndexJobRow;
import com.examhelper.model.Models.TaskRow;
import com.examhelper.store.Db;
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

    @Autowired
    Db db;

    @Test
    void realUsageFeedsQuotaAndTaskBudgetStopsWithPartial() throws Exception {
        int baseCalls = resetStub(1450, 1408, 5779);
        String admin = adminCookie();
        String code = issueCode(admin);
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

        TaskRow dbTask = db.getTask(taskId);
        assertEquals("PARTIAL", dbTask.status());
        assertEquals("BUDGET_EXHAUSTED", dbTask.stopReason(),
                "DB stop_reason 必须是唯一预算原因");
        assertEquals(7229, dbTask.tokensUsed(), "已发生用量必须保留");
        assertEquals(1, db.listSections(taskId).size(), "已生成章节必须保留");
        assertEquals(1, db.listTraces(taskId).size(), "预算耗尽后不得新增 trace");
        assertEquals(baseCalls + 1, stub.calls(), "预算耗尽后不得发起新的 Writer 调用");
        assertTrue(warnings(task).contains("预算"), "未生成章节应标注预算不足");
        assertFalse(warnings(task).contains("额度不足"), "两类原因不得并存");

        mvc.perform(get("/api/tasks/{id}/guide", taskId).cookie(cookieOf(userCookie)))
                .andExpect(status().isOk());
    }

    @Test
    void dailyQuotaExhaustionStopsRemainingSectionsAndKeepsGeneratedOnes() throws Exception {
        int baseCalls = resetStub(150, 0, 50);
        String admin = adminCookie();
        String code = issueCode(admin);
        String userCookie = register("quota03", code);
        String userId = me(userCookie).path("id").asText();
        setBudget(admin, userId, 300);

        String courseId = createCourse(userCookie, "日额度耗尽课程");
        uploadAndWait(userCookie, courseId);
        String taskId = createTask(userCookie, courseId);

        JsonNode task = awaitTask(userCookie, taskId, "PARTIAL", 90);
        assertEquals("QUOTA_EXHAUSTED", task.path("task").path("stopReason").asText());

        TaskRow dbTask = db.getTask(taskId);
        assertEquals("PARTIAL", dbTask.status());
        assertEquals("QUOTA_EXHAUSTED", dbTask.stopReason(), "DB stop_reason 必须是唯一额度原因");
        assertEquals(200, dbTask.tokensUsed(), "第一章实际用量只累计一次");
        assertEquals(1, db.listSections(taskId).size(), "已生成章节必须保留");
        assertEquals(1, db.listTraces(taskId).size(), "后续章节不得新增 Writer trace");
        assertEquals(baseCalls + 1, stub.calls(), "额度耗尽后不得发起新的 Writer 调用");
        assertEquals(2, task.path("plan").path("chapters").size(), "计划仍保留全部章节");
        assertTrue(warnings(task).contains("额度不足"), "未生成章节应标注额度不足");
        assertFalse(warnings(task).contains("预算"), "两类原因不得并存");

        JsonNode quota = Json.MAPPER.readTree(getBody(userCookie, "/api/me/quota"));
        assertEquals(200, quota.path("usedToday").asLong());
        mvc.perform(get("/api/tasks/{id}/guide", taskId).cookie(cookieOf(userCookie)))
                .andExpect(status().isOk());
    }

    @Test
    void adminResetClearsFastTableButKeepsTracesAndHistoricalPartial() throws Exception {
        resetStub(150, 0, 50);
        String admin = adminCookie();
        String code = issueCode(admin);
        String userCookie = register("quota04", code);
        String userId = me(userCookie).path("id").asText();
        setBudget(admin, userId, 300);

        String courseId = createCourse(userCookie, "充值后历史课程");
        uploadAndWait(userCookie, courseId);
        String taskId = createTask(userCookie, courseId);
        awaitTask(userCookie, taskId, "PARTIAL", 90);

        TaskRow before = db.getTask(taskId);
        int traceCount = db.listTraces(taskId).size();
        assertEquals("QUOTA_EXHAUSTED", before.stopReason());

        mvc.perform(post("/api/admin/users/{id}/quota/reset", userId)
                        .cookie(cookieOf(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk());
        assertEquals(0, Json.MAPPER.readTree(getBody(userCookie, "/api/me/quota"))
                .path("usedToday").asLong(), "充值后当日快表用量归零");

        TaskRow after = db.getTask(taskId);
        assertEquals("PARTIAL", after.status(), "历史 PARTIAL 状态不得改写");
        assertEquals("QUOTA_EXHAUSTED", after.stopReason(), "历史停止原因不得改写");
        assertEquals(before.tokensUsed(), after.tokensUsed());
        assertEquals(before.finishedAt(), after.finishedAt());
        assertEquals(traceCount, db.listTraces(taskId).size(), "充值不得删除历史 trace");
    }

    @Test
    void firstCandidateWinsWhenStopQuotaBudgetAndNaturalDoneRace() throws Exception {
        int baseCalls = resetStub(1500, 0, 500);
        // 生成执行器单线程，用桩延迟把首章调用固定在途，让停止/额度/预算同时逼近。
        stub.delayMs(1000);
        String admin = adminCookie();
        String code = issueCode(admin);
        String userCookie = register("quota05", code);
        String userId = me(userCookie).path("id").asText();
        setBudget(admin, userId, 100000);

        String courseA = createCourse(userCookie, "竞态课程A");
        uploadAndWait(userCookie, courseA, 2);
        String taskA = createTask(userCookie, courseA);

        long deadline = System.currentTimeMillis() + 30000;
        while (System.currentTimeMillis() < deadline && stub.calls() < baseCalls + 1) {
            Thread.sleep(20);
        }
        assertEquals(baseCalls + 1, stub.calls(), "首章调用必须已在途");

        JsonNode cancel = Json.MAPPER.readTree(mvc.perform(
                        post("/api/tasks/{id}/cancel", taskA).cookie(cookieOf(userCookie)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertEquals("ACCEPTED", cancel.path("controlResult").asText(),
                "首章在途时用户停止必须被接受");
        setBudget(admin, userId, 0);

        awaitTask(userCookie, taskA, "PARTIAL", 60);

        TaskRow a = db.getTask(taskA);
        assertEquals("PARTIAL", a.status());
        assertEquals("USER_STOPPED", a.stopReason(), "用户候选是唯一胜出原因");
        assertEquals(1, db.listSections(taskA).size(), "已生成章节必须保留");
        assertEquals(1, db.listTraces(taskA).size());
        assertEquals(1L, db.listTaskEvents(taskA).stream()
                .filter(e -> "CANCEL".equals(e.phase())).count(), "停止事件只能有一条");
        assertEquals(baseCalls + 1, stub.calls(), "停止后不得发起新的 Writer 调用");
        assertFalse(warnings(awaitTask(userCookie, taskA, "PARTIAL", 10))
                .contains("预算"), "预算候选不得覆盖首个用户原因");
    }

    @Test
    void insufficientQuotaRejectsTaskCreation() throws Exception {
        resetStub(1450, 1408, 5779);
        String admin = adminCookie();
        String code = issueCode(admin);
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

    @Test
    void cancellingCourseAGenerationLeavesBothIndexesRunning() throws Exception {
        resetStub(10, 0, 5);
        stub.delayByKind(StubLlmServer.AgentKind.INDEXER, 1200)
                .delayByKind(StubLlmServer.AgentKind.WRITER, 300);
        try {
            String admin = adminCookie();
            String code = issueCode(admin);
            String userCookie = register("quota06", code);

            String courseA = createCourse(userCookie, "并行索引生成A");
            uploadAndWait(userCookie, courseA, 2);
            String courseB = createCourse(userCookie, "并行索引生成B");
            uploadAndWait(userCookie, courseB, 2);

            startIndex(userCookie, courseA);
            startIndex(userCookie, courseB);
            awaitCondition("两门课程索引必须同时在途", 10_000,
                    () -> stub.calls(StubLlmServer.AgentKind.INDEXER) >= 2);
            JsonNode indexABefore = Json.MAPPER.readTree(getBody(userCookie,
                    "/api/courses/" + courseA + "/index-status"));
            JsonNode indexBBefore = Json.MAPPER.readTree(getBody(userCookie,
                    "/api/courses/" + courseB + "/index-status"));
            assertEquals("RUNNING", indexABefore.path("status").asText());
            assertEquals("RUNNING", indexBBefore.path("status").asText());

            String taskA = createTask(userCookie, courseA);
            awaitCondition("A 生成首章必须已在途", 10_000,
                    () -> stub.calls(StubLlmServer.AgentKind.WRITER) >= 1);
            JsonNode cancel = Json.MAPPER.readTree(mvc.perform(
                            post("/api/tasks/{id}/cancel", taskA)
                                    .cookie(cookieOf(userCookie)))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
            assertEquals("ACCEPTED", cancel.path("controlResult").asText());

            JsonNode task = awaitTask(userCookie, taskA, "PARTIAL", 60);
            assertEquals("USER_STOPPED", task.path("task").path("stopReason").asText());

            awaitIndexDone(userCookie, courseA, 90);
            awaitIndexDone(userCookie, courseB, 90);
            JsonNode indexAAfter = Json.MAPPER.readTree(getBody(userCookie,
                    "/api/courses/" + courseA + "/index-status"));
            JsonNode indexBAfter = Json.MAPPER.readTree(getBody(userCookie,
                    "/api/courses/" + courseB + "/index-status"));
            assertEquals("DONE", indexAAfter.path("status").asText(),
                    "取消 A 的生成不得影响 A 索引");
            assertEquals("DONE", indexBAfter.path("status").asText());
            assertEquals(indexABefore.path("runId").asText(),
                    indexAAfter.path("runId").asText(), "索引 run 不得被重启或替换");
            assertEquals(indexBBefore.path("runId").asText(),
                    indexBAfter.path("runId").asText());
            IndexJobRow jobA = db.currentIndexJob(courseA);
            assertEquals("DONE", jobA.status());
            assertNull(jobA.stopReason());
        } finally {
            stub.clearKindDelays();
            stub.delayMs(0);
        }
    }

    private String issueCode(String adminCookie) throws Exception {
        String body = mvc.perform(post("/api/admin/invites")
                        .cookie(cookieOf(adminCookie))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"count\":1}"))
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
        uploadAndWait(token, courseId, 2);
    }

    private void startIndex(String token, String courseId) throws Exception {
        mvc.perform(post("/api/courses/{id}/index", courseId).cookie(cookieOf(token)))
                .andExpect(status().isOk());
    }

    private void awaitIndexDone(String token, String courseId, int maxSeconds) throws Exception {
        long deadline = System.currentTimeMillis() + maxSeconds * 1000L;
        String current = "";
        while (System.currentTimeMillis() < deadline) {
            JsonNode node = Json.MAPPER.readTree(getBody(token,
                    "/api/courses/" + courseId + "/index-status"));
            current = node.path("status").asText();
            if ("DONE".equals(current)) {
                return;
            }
            assertFalse("FAILED".equals(current) || "PARTIAL".equals(current),
                    "索引未正常完成: " + node);
            Thread.sleep(200);
        }
        throw new AssertionError("索引等待超时，当前状态: " + current);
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

    private void uploadAndWait(String token, String courseId, int chapters) throws Exception {
        byte[] zip = buildZip(chapters);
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

    /** 每个测试重置共享桩，避免上一条用例的屏障、延迟与 usage 串扰。 */
    private static int resetStub(int prompt, int cacheHit, int completion) {
        stub.barrier(1);
        stub.delaySequence();
        stub.delayMs(0);
        stub.clearKindDelays();
        stub.usage(prompt, cacheHit, completion);
        return stub.calls();
    }

    private void setBudget(String admin, String userId, long budget) throws Exception {
        mvc.perform(put("/api/admin/users/{id}/budget", userId)
                        .cookie(cookieOf(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"dailyBudgetTokens\":" + budget + "}"))
                .andExpect(status().isOk());
    }

    private static String warnings(JsonNode task) {
        StringBuilder text = new StringBuilder();
        for (JsonNode warning : task.path("warnings")) {
            text.append(warning.asText()).append('|');
        }
        return text.toString();
    }

    private static byte[] buildZip(int chapters) throws Exception {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream();
             ZipOutputStream zip = new ZipOutputStream(out)) {
            addDocx(zip, "chap1/第一节.docx", "第一章 随机事件与概率",
                    "定义：概率是随机事件发生可能性的度量，记作 P(A)，取值在 0 与 1 之间。");
            if (chapters >= 2) {
                addDocx(zip, "chap2/第二节.docx", "第二章 条件概率",
                        "定义：条件概率描述在事件 B 已发生的条件下事件 A 发生的可能性。");
            }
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