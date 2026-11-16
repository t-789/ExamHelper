package com.examhelper.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.examhelper.model.Models.IndexJobRow;
import com.examhelper.store.Db;
import com.examhelper.support.StubLlmServer;
import com.examhelper.util.Json;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 9.1 多标签页登记：同一用户的两个独立登录会话并发建立索引，
 * 只允许一个 RUNNING run 与一个当前 job，其余 409，数据库不得出现第二条业务事实。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "examhelper.data-dir=target/test-data/index-multitab",
        "examhelper.import-roots=",
        "examhelper.llm.api-key=test-key",
        "examhelper.llm.mock=false",
        "examhelper.llm.max-retries=1",
        "examhelper.auth.enabled=true",
        "examhelper.auth.admin-username=admin",
        "examhelper.auth.admin-password=AdminPass123",
        "examhelper.auth.pbkdf2-iterations=100000",
        "examhelper.auth.csrf-enabled=false",
        "examhelper.invite.required=true",
        "examhelper.quota.enabled=false",
        "examhelper.review.llm-enabled=false",
        "examhelper.review.max-rewrite=0",
        "examhelper.index.batch-size=1",
        "examhelper.index.concurrency=6"
})
class IndexMultiTabConcurrencyTest {

    private static final String RUN = Long.toString(System.currentTimeMillis() % 1_000_000L);

    private static StubLlmServer stub;

    @DynamicPropertySource
    static void llmProperties(DynamicPropertyRegistry registry) throws Exception {
        stub = new StubLlmServer();
        stub.requestAware().usage(100, 0, 20).delayByKind(StubLlmServer.AgentKind.INDEXER, 1500);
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
    void twoLoginSessionsConcurrentlyStartOnlyOneRunningRun() throws Exception {
        String admin = adminCookie();
        String code = issueCode(admin);
        String username = "multitab_" + RUN;
        String first = register(username, code);
        String second = login(username);
        String courseId = createCourse(first, "多标签索引课程");
        uploadAndWait(first, courseId);
        String indexPath = "/api/courses/" + courseId + "/index";

        ExecutorService callers = Executors.newFixedThreadPool(4);
        CountDownLatch together = new CountDownLatch(1);
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                String cookie = i % 2 == 0 ? first : second;
                futures.add(callers.submit(() -> {
                    together.await(5, TimeUnit.SECONDS);
                    return mvc.perform(post(indexPath).cookie(cookieOf(cookie)))
                            .andReturn().getResponse().getStatus();
                }));
            }
            together.countDown();
            int accepted = 0;
            int conflict = 0;
            for (Future<Integer> future : futures) {
                int status = future.get(10, TimeUnit.SECONDS);
                if (status == 200) {
                    accepted++;
                } else {
                    assertEquals(409, status, "同一课程并发只允许一个准入，其余 409");
                    conflict++;
                }
            }
            assertEquals(1, accepted, "两个标签页并发只能有一个 RUNNING run");
            assertEquals(3, conflict);

            assertEquals(1, sqlCount("SELECT COUNT(*) FROM index_job WHERE course_id='"
                    + courseId + "' AND is_current=1"), "当前 job 必须唯一");
            assertEquals(1, sqlCount("SELECT COUNT(*) FROM index_job WHERE course_id='"
                    + courseId + "'"));
            assertEquals(1, sqlCount("SELECT COUNT(*) FROM index_run r JOIN index_job j "
                    + "ON j.job_id=r.job_id WHERE j.course_id='" + courseId
                    + "' AND r.status='RUNNING'"));

            IndexJobRow done = awaitDone(courseId, 30_000);
            assertEquals("DONE", done.status());
            assertEquals(1, sqlCount("SELECT COUNT(*) FROM index_run r JOIN index_job j "
                    + "ON j.job_id=r.job_id WHERE j.course_id='" + courseId + "'"),
                    "收尾后仍只能有一条 run");
            JsonNode refreshed = body(get("/api/courses/{id}/index-status", courseId)
                    .cookie(cookieOf(second)));
            assertEquals("DONE", refreshed.path("status").asText(), "刷新不得回退为 RUNNING");
            assertNotNull(done.currentRunId());
            assertTrue(stub.calls(StubLlmServer.AgentKind.INDEXER) >= 1);
        } finally {
            callers.shutdownNow();
        }
    }

    private IndexJobRow awaitDone(String courseId, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        IndexJobRow last = null;
        while (System.currentTimeMillis() < deadline) {
            last = db.currentIndexJob(courseId);
            if (last != null && !"RUNNING".equals(last.status())) {
                return last;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("索引未终态: " + (last == null ? "null" : last.status()));
    }

    private int sqlCount(String sql) throws Exception {
        return Integer.parseInt(IndexTestSupportBridge.queryString(
                Path.of("target/test-data/index-multitab"), sql));
    }

    /** 复用索引测试基座的 SQL 读取能力，避免复制连接逻辑。 */
    private static final class IndexTestSupportBridge {
        static String queryString(Path dir, String sql) throws Exception {
            try (java.sql.Connection conn = java.sql.DriverManager.getConnection(
                    "jdbc:sqlite:" + dir.resolve("examhelper.db").toAbsolutePath());
                 java.sql.Statement st = conn.createStatement();
                 java.sql.ResultSet rs = st.executeQuery(sql)) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private JsonNode body(org.springframework.test.web.servlet.request
                                  .MockHttpServletRequestBuilder builder) throws Exception {
        MvcResult result = mvc.perform(builder).andReturn();
        assertEquals(200, result.getResponse().getStatus());
        return Json.MAPPER.readTree(result.getResponse()
                .getContentAsString(StandardCharsets.UTF_8));
    }

    private String register(String username, String code) throws Exception {
        MockHttpServletResponse response = mvc.perform(post("/api/auth/register")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"Passw0rd!\","
                                + "\"displayName\":\"多标签用户\",\"inviteCode\":\""
                                + code + "\"}"))
                .andReturn().getResponse();
        assertEquals(201, response.getStatus(), response.getContentAsString(
                StandardCharsets.UTF_8));
        return response.getCookie("EH_SESSION").getValue();
    }

    private String login(String username) throws Exception {
        MockHttpServletResponse response = mvc.perform(post("/api/auth/login")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username
                                + "\",\"password\":\"Passw0rd!\"}"))
                .andReturn().getResponse();
        assertEquals(200, response.getStatus());
        assertNotNull(response.getCookie("EH_SESSION"));
        return response.getCookie("EH_SESSION").getValue();
    }

    private String issueCode(String adminCookie) throws Exception {
        String body = mvc.perform(post("/api/admin/invites")
                        .cookie(cookieOf(adminCookie))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"count\":1}"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return Json.MAPPER.readTree(body).path("codes").path(0).asText();
    }

    private String adminCookie() throws Exception {
        MockHttpServletResponse response = mvc.perform(post("/api/auth/login")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"AdminPass123\"}"))
                .andReturn().getResponse();
        assertEquals(200, response.getStatus());
        return response.getCookie("EH_SESSION").getValue();
    }

    private String createCourse(String cookie, String name) throws Exception {
        String body = mvc.perform(post("/api/courses").cookie(cookieOf(cookie))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\",\"type\":\"HARD\"}"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return Json.MAPPER.readTree(body).path("id").asText();
    }

    private void uploadAndWait(String cookie, String courseId) throws Exception {
        byte[] zip = zip(Map.of("课件/第一章.docx", docx("第一章 概率基础",
                "定义：概率是随机事件发生可能性的度量。",
                "定理：互斥事件满足 P(A∪B)=P(A)+P(B)。")));
        assertEquals(200, mvc.perform(multipart("/api/courses/{id}/upload", courseId)
                        .file(new MockMultipartFile("file", "materials.zip",
                                "application/zip", zip))
                        .cookie(cookieOf(cookie)))
                .andReturn().getResponse().getStatus());
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            JsonNode state = body(get("/api/courses/{id}/import-status", courseId)
                    .cookie(cookieOf(cookie)));
            if ("DONE".equals(state.path("status").asText())) {
                return;
            }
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

    private static Cookie cookieOf(String token) {
        return new Cookie("EH_SESSION", token);
    }
}