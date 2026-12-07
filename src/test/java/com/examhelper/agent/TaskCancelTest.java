package com.examhelper.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;


import com.examhelper.model.Models.TaskRow;
import com.examhelper.store.Db;
import com.examhelper.util.Json;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 生成取消接口幂等：DONE/FAILED/PARTIAL/非 RUNNING 返回真实状态与操作结果；
 * 重复取消不新增候选、不改原时间；越权统一 404 且请求前后 DB 不变。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "examhelper.data-dir=target/test-data/task-cancel",
        "examhelper.import-roots=",
        "examhelper.llm.api-key=",
        "examhelper.llm.mock=false",
        "examhelper.auth.enabled=true",
        "examhelper.auth.admin-username=admin",
        "examhelper.auth.admin-password=AdminPass123",
        "examhelper.auth.pbkdf2-iterations=100000",
        "examhelper.auth.csrf-enabled=false",
        "examhelper.quota.enabled=false",
        "examhelper.review.llm-enabled=false",
        "examhelper.review.max-rewrite=0"
})
class TaskCancelTest {

    private static final String RUN = Long.toString(System.currentTimeMillis() % 1_000_000L);

    @Autowired
    MockMvc mvc;

    @Autowired
    Db db;

    @Test
    void runningCancelIsIdempotentAndExposesRefreshState() throws Exception {
        String cookie = ownerCookie("cancel01");
        String courseId = createCourse(cookie, "取消幂等课程");
        String taskId = seedTask(courseId, "RUNNING", null, null);

        JsonNode first = cancel(cookie, taskId);
        assertEquals(taskId, first.path("taskId").asText());
        assertTrue(first.path("cancelAccepted").asBoolean(), "首次停止必须被接受");
        assertEquals("ACCEPTED", first.path("controlResult").asText());
        assertEquals("RUNNING", first.path("status").asText());
        assertTrue(first.path("stopReason").isNull(), "候选不是最终原因");
        assertTrue(first.path("error").isNull());
        assertEquals("已受理停止请求，将在当前章节完成后停止",
                first.path("message").asText());

        Db.TaskControlState state = db.taskControlState(taskId);
        assertTrue(state.cancelRequested());
        assertNotNull(state.cancelRequestedAt());
        assertEquals("USER_STOPPED", state.pendingStopReason());
        long candidateAt = state.pendingStopAt();

        JsonNode second = cancel(cookie, taskId);
        assertFalse(second.path("cancelAccepted").asBoolean(), "重复请求不得再次接受");
        assertEquals("ALREADY_REQUESTED", second.path("controlResult").asText());
        assertEquals("RUNNING", second.path("status").asText());
        assertTrue(second.path("stopReason").isNull());

        Db.TaskControlState repeated = db.taskControlState(taskId);
        assertEquals("USER_STOPPED", repeated.pendingStopReason(), "原因不得被改写");
        assertEquals(candidateAt, repeated.pendingStopAt(), "候选时间不得被改写");
        assertEquals(state.cancelRequestedAt(), repeated.cancelRequestedAt());
        assertEquals("RUNNING", db.getTask(taskId).status());

        JsonNode detail = getBodyNode(cookie, "/api/tasks/" + taskId);
        assertTrue(detail.path("cancelRequested").asBoolean(), "刷新后应恢复停止中间态");
        assertEquals(state.cancelRequestedAt(), detail.path("cancelRequestedAt").asLong());
        assertTrue(detail.has("sections"), "原有 sections 不得改变");
        assertTrue(detail.has("traces"), "原有 traces 不得改变");
        assertTrue(detail.has("tokens"), "原有 tokens 不得改变");
        assertFalse(detail.has("pendingStopReason"), "内部候选不得进入接口");
    }

    @Test
    void doneCancelReturnsAlreadyDoneAndDoesNotMutate() throws Exception {
        String cookie = ownerCookie("cancel02");
        String courseId = createCourse(cookie, "已完成课程");
        String taskId = seedTask(courseId, "DONE", null, null);

        JsonNode resp = cancel(cookie, taskId);
        assertFalse(resp.path("cancelAccepted").asBoolean());
        assertEquals("ALREADY_DONE", resp.path("controlResult").asText());
        assertEquals("DONE", resp.path("status").asText());
        assertTrue(resp.path("stopReason").isNull());
        assertTrue(resp.path("message").asText().contains("无需取消"));

        TaskRow task = db.getTask(taskId);
        assertEquals("DONE", task.status());
        assertNull(task.stopReason(), "DONE 不得被改写为停止");
        Db.TaskControlState state = db.taskControlState(taskId);
        assertFalse(state.cancelRequested());
        assertNull(state.pendingStopReason(), "DONE 后不得补写候选");
    }

    @Test
    void failedCancelReturnsRealError() throws Exception {
        String cookie = ownerCookie("cancel03");
        String courseId = createCourse(cookie, "失败课程");
        String taskId = seedTask(courseId, "FAILED", "模型服务不可用", null);

        JsonNode resp = cancel(cookie, taskId);
        assertFalse(resp.path("cancelAccepted").asBoolean());
        assertEquals("NOT_RUNNING", resp.path("controlResult").asText());
        assertEquals("FAILED", resp.path("status").asText());
        assertEquals("模型服务不可用", resp.path("error").asText(), "FAILED 必须返回真实错误");
        assertEquals("模型服务不可用", resp.path("message").asText());
        assertTrue(resp.path("stopReason").isNull());

        TaskRow task = db.getTask(taskId);
        assertEquals("FAILED", task.status());
        assertEquals("模型服务不可用", task.error());
        assertNull(task.stopReason());
        assertNull(db.taskControlState(taskId).pendingStopReason());
    }

    @Test
    void interruptedIsNotRunningAndPendingStopsImmediately() throws Exception {
        String cookie = ownerCookie("cancel04");
        String courseId = createCourse(cookie, "非运行课程");
        String interrupted = seedTask(courseId, "INTERRUPTED", null, null);
        String pending = seedTask(courseId, "PENDING", null, null);

        JsonNode interruptedResp = cancel(cookie, interrupted);
        assertFalse(interruptedResp.path("cancelAccepted").asBoolean());
        assertEquals("NOT_RUNNING", interruptedResp.path("controlResult").asText());
        assertTrue(interruptedResp.path("message").asText().contains("未在运行"));
        assertNull(db.taskControlState(interrupted).pendingStopReason());

        JsonNode pendingResp = cancel(cookie, pending);
        assertTrue(pendingResp.path("cancelAccepted").asBoolean());
        assertEquals("ACCEPTED", pendingResp.path("controlResult").asText());
        assertEquals("PARTIAL", pendingResp.path("status").asText());
        assertEquals("USER_STOPPED", pendingResp.path("stopReason").asText());
        assertEquals("排队中的任务已取消", pendingResp.path("message").asText());
        TaskRow stopped = db.getTask(pending);
        assertEquals("PARTIAL", stopped.status());
        assertEquals("USER_STOPPED", stopped.stopReason());

        JsonNode second = cancel(cookie, pending);
        assertFalse(second.path("cancelAccepted").asBoolean());
        assertEquals("ALREADY_PARTIAL", second.path("controlResult").asText());
    }

    @Test
    void partialCancelKeepsOriginalReason() throws Exception {
        String cookie = ownerCookie("cancel05");
        String courseId = createCourse(cookie, "部分完成课程");
        String taskId = seedTask(courseId, "PARTIAL", null, "QUOTA_EXHAUSTED");

        JsonNode resp = cancel(cookie, taskId);
        assertFalse(resp.path("cancelAccepted").asBoolean());
        assertEquals("ALREADY_PARTIAL", resp.path("controlResult").asText());
        assertEquals("PARTIAL", resp.path("status").asText());
        assertEquals("QUOTA_EXHAUSTED", resp.path("stopReason").asText(),
                "重复取消不得覆盖原原因");

        TaskRow task = db.getTask(taskId);
        assertEquals("PARTIAL", task.status());
        assertEquals("QUOTA_EXHAUSTED", task.stopReason());
        assertNull(db.taskControlState(taskId).pendingStopReason());
    }

    @Test
    void foreignUserAndAdminGet404WithoutMutation() throws Exception {
        String owner = ownerCookie("cancel06");
        String other = ownerCookie("cancel07");
        String courseId = createCourse(owner, "越权课程");
        String taskId = seedTask(courseId, "RUNNING", null, null);

        for (String cookie : new String[]{other, adminCookie()}) {
            MockHttpServletResponse response = mvc.perform(
                            post("/api/tasks/{id}/cancel", taskId).cookie(cookieOf(cookie)))
                    .andExpect(status().isNotFound())
                    .andReturn().getResponse();
            String body = response.getContentAsString(StandardCharsets.UTF_8);
            assertFalse(body.contains("controlResult"), "越权响应不得暴露操作结果");
            assertFalse(body.contains("cancelAccepted"));
            assertFalse(body.contains("USER_STOPPED"));
        }

        TaskRow task = db.getTask(taskId);
        assertEquals("RUNNING", task.status(), "越权请求不得改变状态");
        assertNull(task.stopReason());
        Db.TaskControlState state = db.taskControlState(taskId);
        assertFalse(state.cancelRequested());
        assertNull(state.pendingStopReason());
    }

    @Test
    void twoLoggedInTabsCancelConcurrentlyAndWriteSingleCandidate() throws Exception {
        String firstTab = ownerCookie("tabs");
        String username = "tabs_" + RUN;
        String secondTab = login(username);
        String courseId = createCourse(firstTab, "双标签课程");
        String taskId = seedTask(courseId, "RUNNING", null, null);

        ExecutorService callers = Executors.newFixedThreadPool(2);
        CountDownLatch together = new CountDownLatch(1);
        try {
            List<Future<JsonNode>> futures = new ArrayList<>();
            for (String cookie : List.of(firstTab, secondTab)) {
                futures.add(callers.submit(() -> {
                    together.await(5, TimeUnit.SECONDS);
                    return cancel(cookie, taskId);
                }));
            }
            together.countDown();
            List<JsonNode> responses = new ArrayList<>();
            for (Future<JsonNode> future : futures) {
                responses.add(future.get(5, TimeUnit.SECONDS));
            }
            long accepted = responses.stream()
                    .filter(r -> r.path("cancelAccepted").asBoolean()).count();
            assertEquals(1, accepted, "双标签同时停止只能有一个首个候选");
            assertEquals(1, responses.stream()
                    .filter(r -> "ALREADY_REQUESTED".equals(r.path("controlResult").asText()))
                    .count(), "另一个标签页必须返回同一候选状态");
            for (JsonNode response : responses) {
                assertEquals("RUNNING", response.path("status").asText());
                assertTrue(response.path("stopReason").isNull());
            }

            Db.TaskControlState state = db.taskControlState(taskId);
            assertEquals("USER_STOPPED", state.pendingStopReason());
            long candidateAt = state.pendingStopAt();
            JsonNode repeated = cancel(secondTab, taskId);
            assertFalse(repeated.path("cancelAccepted").asBoolean());
            Db.TaskControlState after = db.taskControlState(taskId);
            assertEquals(candidateAt, after.pendingStopAt(), "重复停止不得改写候选时间");
            assertEquals(state.cancelRequestedAt(), after.cancelRequestedAt());
            assertEquals("RUNNING", db.getTask(taskId).status());
            assertNull(db.getTask(taskId).stopReason(), "候选尚未形成最终原因");
        } finally {
            callers.shutdownNow();
        }
    }

    @Test
    void terminalBoundaryConditionalUpdateKeepsFirstWinner() throws Exception {
        String cookie = ownerCookie("bounds");
        String courseId = createCourse(cookie, "终态边界课程");
        long now = System.currentTimeMillis();

        String quotaWins = seedTask(courseId, "RUNNING", null, null);
        assertEquals(1, db.requestTaskStopCandidate(quotaWins, "QUOTA_EXHAUSTED", false, now));
        assertEquals(0, db.requestTaskStopCandidate(quotaWins, "USER_STOPPED", true, now + 1),
                "首个候选不得被后到的用户停止覆盖");
        assertTrue(db.finishTask(quotaWins, "DONE", null, null, 100, now + 2));
        TaskRow quotaTask = db.getTask(quotaWins);
        assertEquals("PARTIAL", quotaTask.status());
        assertEquals("QUOTA_EXHAUSTED", quotaTask.stopReason());
        assertEquals(100, quotaTask.tokensUsed());
        assertFalse(db.finishTask(quotaWins, "FAILED", "late", null, 200, now + 3),
                "终态后的条件更新必须失败");
        assertEquals("PARTIAL", db.getTask(quotaWins).status());
        assertEquals(100, db.getTask(quotaWins).tokensUsed(), "失败者不得改写用量");
        assertFalse(db.taskControlState(quotaWins).cancelRequested(),
                "额度候选不得伪造用户取消标记");

        String userWins = seedTask(courseId, "RUNNING", null, null);
        assertEquals(1, db.requestTaskStopCandidate(userWins, "USER_STOPPED", true, now));
        Db.TaskControlState userState = db.taskControlState(userWins);
        assertTrue(db.finishTask(userWins, "DONE", null, null, 50, now + 1));
        TaskRow userTask = db.getTask(userWins);
        assertEquals("PARTIAL", userTask.status());
        assertEquals("USER_STOPPED", userTask.stopReason());
        assertEquals(userState.cancelRequestedAt(),
                db.taskControlState(userWins).cancelRequestedAt(), "停止时间不得被终态改写");

        String failedWins = seedTask(courseId, "RUNNING", null, null);
        assertTrue(db.finishTask(failedWins, "FAILED", "模型服务不可用", null, 20, now));
        assertEquals(0, db.requestTaskStopCandidate(failedWins, "USER_STOPPED", true, now + 1),
                "FAILED 后不得补写候选");
        assertFalse(db.finishTask(failedWins, "PARTIAL", null, "USER_STOPPED", 30, now + 2));
        TaskRow failedTask = db.getTask(failedWins);
        assertEquals("FAILED", failedTask.status());
        assertNull(failedTask.stopReason(), "FAILED 不得携带停止原因");
        assertEquals("模型服务不可用", failedTask.error());
        assertEquals(20, failedTask.tokensUsed());
        assertNull(db.taskControlState(failedWins).pendingStopReason());
    }

    private String login(String username) throws Exception {
        MockHttpServletResponse response = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"Passw0rd!\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse();
        assertNotNull(response.getCookie("EH_SESSION"));
        return response.getCookie("EH_SESSION").getValue();
    }

    private JsonNode cancel(String cookie, String taskId) throws Exception {
        String body = mvc.perform(post("/api/tasks/{id}/cancel", taskId).cookie(cookieOf(cookie)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return Json.MAPPER.readTree(body);
    }

    private JsonNode getBodyNode(String cookie, String path) throws Exception {
        String body = mvc.perform(get(path).cookie(cookieOf(cookie)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return Json.MAPPER.readTree(body);
    }

    private String seedTask(String courseId, String status, String error, String stopReason) {
        long now = System.currentTimeMillis();
        boolean terminal = "DONE".equals(status) || "FAILED".equals(status)
                || "PARTIAL".equals(status);
        String taskId = Json.id();
        db.insertTask(new TaskRow(taskId, courseId, "整理必考点", status, error, 0, null,
                now, terminal ? now : 0, null, "standard", false, null, 0, null));
        if (stopReason != null) {
            db.setTaskStopReason(taskId, stopReason);
        }
        return taskId;
    }

    private String ownerCookie(String base) throws Exception {
        String admin = adminCookie();
        String code = issueCode(admin);
        return register(base, code);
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
                                + "\"displayName\":\"取消用户\",\"inviteCode\":\""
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

    private static Cookie cookieOf(String token) {
        return new Cookie("EH_SESSION", token);
    }
}