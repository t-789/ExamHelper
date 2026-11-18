package com.examhelper.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.IndexJobRow;
import com.examhelper.model.Models.IndexRunRow;
import com.examhelper.model.Models.TaskRow;
import com.examhelper.model.Models.UploadSessionRow;
import com.examhelper.store.Db;
import com.examhelper.util.Json;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * 9.2 权限矩阵（design 2.4.4 第 9 条）：
 * 非所有者与管理员对他人索引中断、生成取消、上传会话查询/分片/完成、文档重试
 * 一律 404，请求前后 DB 不变，响应不泄露状态、进度、停止原因或服务器路径。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "examhelper.data-dir=target/test-data/security-matrix",
        "examhelper.import-roots=",
        "examhelper.llm.api-key=",
        "examhelper.llm.mock=false",
        "examhelper.auth.enabled=true",
        "examhelper.auth.admin-username=admin",
        "examhelper.auth.admin-password=AdminPass123",
        "examhelper.auth.pbkdf2-iterations=100000",
        "examhelper.auth.csrf-enabled=false",
        "examhelper.invite.required=true",
        "examhelper.quota.enabled=false",
        "examhelper.review.llm-enabled=false",
        "examhelper.review.max-rewrite=0"
})
class SecurityMatrixTest {

    private static final String RUN = UUID.randomUUID().toString()
            .replace("-", "").substring(0, 12);
    private static final int MIB = 1024 * 1024;

    @Autowired
    MockMvc mvc;

    @Autowired
    Db db;

    @Test
    void foreignUserAndAdminGet404ForEverySensitiveEndpointWithoutMutation() throws Exception {
        Registration owner = register("secowner");
        String other = register("secother").cookie();
        String admin = adminCookie();
        String courseId = createCourse(owner.cookie(), "权限矩阵课程");
        String ownerId = db.getCourseOwner(courseId);
        assertNotNull(ownerId);
        assertEquals(owner.userId(), ownerId);

        long now = System.currentTimeMillis();
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String jobId = "sec-job-" + suffix;
        String runId = "sec-run-" + suffix;
        db.createIndexJob(jobId, courseId, ownerId, 1, 0, 1, 0, 120000, "offline", now);
        db.createIndexRun(runId, jobId, 1, null, 0, now);
        db.markIndexJobCurrentRun(jobId, runId, now);
        db.requestIndexStopCandidate(runId, "QUOTA_EXHAUSTED", false, now);

        String taskId = "sec-task-" + suffix;
        db.insertTask(new TaskRow(taskId, courseId, "整理必考点", "RUNNING", null, 0, null,
                now, 0, null, "standard", false, null, 0, null));
        db.requestTaskStopCandidate(taskId, "BUDGET_EXHAUSTED", false, now);

        String uploadId = "sec-upload-" + suffix;
        db.insertUploadSession(new UploadSessionRow(uploadId, courseId, ownerId, "client-token",
                "课件.zip", 2L * MIB, now, MIB, 2, 0, "UPLOADING", null, null, null,
                now, now, now + 3600_000, null));

        String docId = "sec-doc-" + suffix;
        db.insertDocument(new DocumentRow(docId, courseId, "课件/损坏.docx", "docx", "LECTURE",
                0, 0, 0, 0, "解析失败", "ERROR", 0, 0, 0), "sha-sec-doc");

        Snapshot before = snapshot(courseId, jobId, runId, taskId, uploadId, docId);
        for (String cookie : List.of(other, admin)) {
            assertNotFound(post("/api/courses/{id}/index/cancel", courseId)
                    .cookie(cookieOf(cookie)), courseId, taskId, uploadId, docId);
            assertNotFound(post("/api/tasks/{id}/cancel", taskId)
                    .cookie(cookieOf(cookie)), courseId, taskId, uploadId, docId);
            assertNotFound(post("/api/tasks/{id}/retry", taskId)
                    .cookie(cookieOf(cookie)), courseId, taskId, uploadId, docId);
            assertNotFound(get("/api/courses/{id}/upload-sessions", courseId)
                    .param("active", "true").cookie(cookieOf(cookie)),
                    courseId, taskId, uploadId, docId);
            assertNotFound(get("/api/courses/{id}/upload-sessions/{u}", courseId, uploadId)
                    .cookie(cookieOf(cookie)), courseId, taskId, uploadId, docId);
            assertNotFound(put("/api/courses/{id}/upload-sessions/{u}/chunks/{i}",
                    courseId, uploadId, 0)
                    .cookie(cookieOf(cookie))
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .content(new byte[]{1, 2, 3}), courseId, taskId, uploadId, docId);
            assertNotFound(post("/api/courses/{id}/upload-sessions/{u}/complete",
                    courseId, uploadId).cookie(cookieOf(cookie)),
                    courseId, taskId, uploadId, docId);
            assertNotFound(post("/api/courses/{id}/documents/{d}/retry", courseId, docId)
                    .cookie(cookieOf(cookie))
                    .header("Idempotency-Key", "sec-retry-key")
                    .contentType(MediaType.APPLICATION_JSON).content("{}"),
                    courseId, taskId, uploadId, docId);
            assertEquals(before, snapshot(courseId, jobId, runId, taskId, uploadId, docId),
                    "越权请求不得改变索引、任务、上传会话或文档状态");
        }
    }

    private void assertNotFound(MockHttpServletRequestBuilder request, String courseId,
                                String taskId, String uploadId, String docId) throws Exception {
        MockHttpServletResponse response = mvc.perform(request).andReturn().getResponse();
        assertEquals(404, response.getStatus(), "越权统一 404");
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertEquals("NOT_FOUND", Json.MAPPER.readTree(body).path("code").asText());
        for (String leak : List.of("RUNNING", "PARTIAL", "USER_STOPPED", "QUOTA_EXHAUSTED",
                "BUDGET_EXHAUSTED", "stopReason", "currentFiles", "processedFiles", "relPath",
                "uploadId", "进度", "停止", "课件/损坏.docx", "target/test-data", "/Users/",
                courseId, taskId, uploadId, docId)) {
            assertFalse(body.contains(leak), "越权响应不得泄露 " + leak + "，实际 " + body);
        }
    }

    private Snapshot snapshot(String courseId, String jobId, String runId, String taskId,
                              String uploadId, String docId) throws Exception {
        IndexJobRow job = db.getIndexJob(jobId);
        IndexRunRow run = db.getIndexRun(runId);
        Db.TaskControlState control = db.taskControlState(taskId);
        TaskRow task = db.getTask(taskId);
        UploadSessionRow upload = db.getUploadSession(uploadId);
        DocumentRow document = db.getDocument(docId);
        return new Snapshot(courseId, job.status(), job.stopReason(), job.currentRunId(),
                run.status(), run.pendingStopReason(), run.pendingStopAt(),
                task.status(), task.stopReason(), control.cancelRequested(),
                control.cancelRequestedAt(), control.pendingStopReason(), control.pendingStopAt(),
                upload.status(), upload.receivedChunks(), upload.importJobId(),
                document.status(), document.skipReason(),
                queryLong("SELECT COUNT(*) FROM document_retry WHERE document_id=?", docId));
    }

    private long queryLong(String sql, Object... args) throws Exception {
        try (java.sql.Connection conn = java.sql.DriverManager.getConnection(
                "jdbc:sqlite:" + java.nio.file.Path.of("target/test-data/security-matrix")
                        .resolve("examhelper.db").toAbsolutePath());
             java.sql.PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    private record Registration(String cookie, String userId) {
    }

    private record Snapshot(String courseId, String jobStatus, String jobStopReason,
                            String currentRunId, String runStatus, String runPendingReason,
                            Long runPendingAt, String taskStatus, String taskStopReason,
                            boolean cancelRequested, Long cancelRequestedAt,
                            String taskPendingReason, Long taskPendingAt, String uploadStatus,
                            int receivedChunks, String importJobId, String docStatus,
                            String docSkipReason, long retryCount) {
    }

    private Registration register(String base) throws Exception {
        String admin = adminCookie();
        String code = issueCode(admin);
        String username = base + "_" + RUN;
        MockHttpServletResponse response = mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"Passw0rd!\","
                                + "\"displayName\":\"权限用户\",\"inviteCode\":\"" + code + "\"}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .status().isCreated())
                .andReturn().getResponse();
        Cookie session = response.getCookie("EH_SESSION");
        assertNotNull(session);
        String userId = Json.MAPPER.readTree(response.getContentAsString(StandardCharsets.UTF_8))
                .path("user").path("id").asText();
        assertNotNull(userId);
        return new Registration(session.getValue(), userId);
    }

    private String issueCode(String adminCookie) throws Exception {
        String body = mvc.perform(post("/api/admin/invites")
                        .cookie(cookieOf(adminCookie))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"count\":1}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return Json.MAPPER.readTree(body).path("codes").path(0).asText();
    }

    private String adminCookie() throws Exception {
        MockHttpServletResponse response = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"AdminPass123\"}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .status().isOk())
                .andReturn().getResponse();
        return response.getCookie("EH_SESSION").getValue();
    }

    private String createCourse(String token, String name) throws Exception {
        String body = mvc.perform(post("/api/courses")
                        .cookie(cookieOf(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\",\"type\":\"HARD\"}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return Json.MAPPER.readTree(body).path("id").asText();
    }

    private static Cookie cookieOf(String token) {
        return new Cookie("EH_SESSION", token);
    }
}
