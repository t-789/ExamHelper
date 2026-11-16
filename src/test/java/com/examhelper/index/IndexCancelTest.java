package com.examhelper.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.examhelper.model.Models.IndexJobRow;
import com.examhelper.model.Models.IndexRunRow;
import com.examhelper.store.Db;
import com.examhelper.util.Json;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 索引停止接口幂等：首次只写候选，重复返回同一状态；
 * PARTIAL/DONE/FAILED/INTERRUPTED/IDLE 各自返回真实操作结果；越权统一 404。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "examhelper.data-dir=target/test-data/index-cancel",
        "examhelper.import-roots=",
        "examhelper.llm.api-key=",
        "examhelper.llm.mock=false",
        "examhelper.auth.enabled=true",
        "examhelper.auth.admin-username=admin",
        "examhelper.auth.admin-password=AdminPass123",
        "examhelper.auth.pbkdf2-iterations=100000",
        "examhelper.auth.csrf-enabled=false",
        "examhelper.quota.enabled=false",
        "examhelper.review.llm-enabled=false"
})
class IndexCancelTest {

    private static final String RUN = Long.toString(System.currentTimeMillis() % 1_000_000L);

    @Autowired
    MockMvc mvc;

    @Autowired
    Db db;

    @Test
    void runningStopIsAcceptedOnceThenTurnsIntoPartialWithOriginalReason() throws Exception {
        String cookie = ownerCookie("idx01");
        String courseId = createCourse(cookie, "索引停止课程");
        Seeded seeded = seedRunning(courseId);

        JsonNode first = stop(cookie, courseId);
        assertTrue(first.path("stopAccepted").asBoolean(), "首次停止必须被接受");
        assertEquals("ACCEPTED", first.path("controlResult").asText());
        assertEquals("RUNNING", first.path("status").asText());
        assertEquals("CHUNK_INDEX", first.path("phase").asText());
        assertTrue(first.path("stopReason").isNull(), "候选不是最终原因");
        assertTrue(first.path("stopRequested").asBoolean());
        assertEquals(seeded.jobId(), first.path("jobId").asText());
        assertEquals(seeded.runId(), first.path("runId").asText());

        IndexRunRow run = db.getIndexRun(seeded.runId());
        assertEquals("USER_STOPPED", run.pendingStopReason());
        assertTrue(run.stopRequested());
        assertNull(run.stopReason());
        long candidateAt = run.pendingStopAt();

        JsonNode second = stop(cookie, courseId);
        assertFalse(second.path("stopAccepted").asBoolean());
        assertEquals("ALREADY_REQUESTED", second.path("controlResult").asText());
        assertEquals("RUNNING", second.path("status").asText());
        IndexRunRow repeated = db.getIndexRun(seeded.runId());
        assertEquals("USER_STOPPED", repeated.pendingStopReason());
        assertEquals(candidateAt, repeated.pendingStopAt(), "重复请求不得改候选时间");

        long now = System.currentTimeMillis();
        assertTrue(db.finishIndex(seeded.runId(), seeded.jobId(), "DONE", "DONE", null, null,
                1, 1, 1, 0, 1, 0, 10, 5, 1, true, now));
        JsonNode third = stop(cookie, courseId);
        assertFalse(third.path("stopAccepted").asBoolean());
        assertEquals("ALREADY_PARTIAL", third.path("controlResult").asText());
        assertEquals("PARTIAL", third.path("status").asText());
        assertEquals("USER_STOPPED", third.path("stopReason").asText(),
                "重复停止不得覆盖原原因");
        assertFalse(third.path("stopRequested").asBoolean(), "终态不再显示停止中");

        IndexJobRow job = db.getIndexJob(seeded.jobId());
        assertEquals("PARTIAL", job.status());
        assertEquals("USER_STOPPED", job.stopReason());
    }

    @Test
    void doneFailedAndInterruptedReturnRealControlResult() throws Exception {
        String cookie = ownerCookie("idx02");
        String doneCourse = createCourse(cookie, "索引已完成");
        Seeded done = seedRunning(doneCourse);
        db.finishIndex(done.runId(), done.jobId(), "DONE", "DONE", null, null,
                1, 1, 1, 0, 1, 0, 10, 5, 1, true, System.currentTimeMillis());
        JsonNode doneResp = stop(cookie, doneCourse);
        assertEquals("ALREADY_DONE", doneResp.path("controlResult").asText());
        assertEquals("DONE", doneResp.path("status").asText());
        assertTrue(doneResp.path("stopReason").isNull());
        assertFalse(doneResp.path("stopAccepted").asBoolean());
        assertNull(db.getIndexRun(done.runId()).pendingStopReason());

        String failedCourse = createCourse(cookie, "索引失败");
        Seeded failed = seedRunning(failedCourse);
        db.finishIndex(failed.runId(), failed.jobId(), "FAILED", "FAILED", null,
                "INDEX_MAP_FAILED", 1, 1, 1, 0, 1, 0, 10, 5, 0, false,
                System.currentTimeMillis());
        JsonNode failedResp = stop(cookie, failedCourse);
        assertEquals("NOT_RUNNING", failedResp.path("controlResult").asText());
        assertEquals("FAILED", failedResp.path("status").asText());
        assertEquals("INDEX_MAP_FAILED", failedResp.path("lastError").asText(),
                "FAILED 必须返回真实错误");
        assertNull(db.getIndexRun(failed.runId()).pendingStopReason());

        String interruptedCourse = createCourse(cookie, "索引已中断");
        Seeded interrupted = seedRunning(interruptedCourse);
        assertTrue(db.markIndexInterrupted(interrupted.jobId(), interrupted.runId(),
                System.currentTimeMillis()));
        JsonNode interruptedResp = stop(cookie, interruptedCourse);
        assertEquals("NOT_RUNNING", interruptedResp.path("controlResult").asText());
        assertEquals("INTERRUPTED", interruptedResp.path("status").asText());
        assertNull(db.getIndexRun(interrupted.runId()).pendingStopReason());
    }

    @Test
    void idleCourseReturnsNotRunningWithoutCreatingJob() throws Exception {
        String cookie = ownerCookie("idx03");
        String courseId = createCourse(cookie, "未索引课程");

        JsonNode resp = stop(cookie, courseId);
        assertFalse(resp.path("stopAccepted").asBoolean());
        assertEquals("NOT_RUNNING", resp.path("controlResult").asText());
        assertEquals("IDLE", resp.path("status").asText());
        assertNull(db.currentIndexJob(courseId), "停止空课程不得创建 job");
    }

    @Test
    void foreignUserAndAdminGet404WithoutMutation() throws Exception {
        String owner = ownerCookie("idx04");
        String other = ownerCookie("idx05");
        String courseId = createCourse(owner, "索引越权课程");
        Seeded seeded = seedRunning(courseId);

        for (String cookie : new String[]{other, adminCookie()}) {
            MockHttpServletResponse response = mvc.perform(
                            post("/api/courses/{id}/index/cancel", courseId)
                                    .cookie(cookieOf(cookie)))
                    .andExpect(status().isNotFound())
                    .andReturn().getResponse();
            String body = response.getContentAsString(StandardCharsets.UTF_8);
            assertFalse(body.contains("controlResult"), "越权响应不得暴露操作结果");
            assertFalse(body.contains("stopAccepted"));
            assertFalse(body.contains("USER_STOPPED"));
        }

        IndexJobRow job = db.getIndexJob(seeded.jobId());
        assertEquals("RUNNING", job.status(), "越权请求不得改变状态");
        IndexRunRow run = db.getIndexRun(seeded.runId());
        assertEquals("RUNNING", run.status());
        assertFalse(run.stopRequested());
        assertNull(run.pendingStopReason());
        assertEquals("RUNNING", stop(owner, courseId).path("status").asText(),
                "所有者仍可正常停止");
    }

    private JsonNode stop(String cookie, String courseId) throws Exception {
        String body = mvc.perform(post("/api/courses/{id}/index/cancel", courseId)
                        .cookie(cookieOf(cookie)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return Json.MAPPER.readTree(body);
    }

    private Seeded seedRunning(String courseId) {
        long now = System.currentTimeMillis();
        String jobId = "job-" + Json.id();
        String runId = "run-" + Json.id();
        db.createIndexJob(jobId, courseId, db.getCourseOwner(courseId), 1, 0, 1, 0,
                120000, "offline", now);
        db.createIndexRun(runId, jobId, 1, null, 0, now);
        db.markIndexJobCurrentRun(jobId, runId, now);
        return new Seeded(jobId, runId);
    }

    private record Seeded(String jobId, String runId) {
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
                                + "\"displayName\":\"索引用户\",\"inviteCode\":\""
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