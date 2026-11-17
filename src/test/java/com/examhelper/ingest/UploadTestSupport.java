package com.examhelper.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.examhelper.auth.InviteService;
import com.examhelper.model.Models.Course;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.store.Db;
import com.examhelper.util.Json;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** 分片上传测试基座：真实 SQLite、真实文件目录、MockMvc 走完整鉴权链路。 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "examhelper.data-dir=target/test-data/upload",
        "examhelper.import-roots=",
        "examhelper.llm.api-key=",
        "examhelper.llm.mock=true",
        "examhelper.auth.enabled=true",
        "examhelper.auth.admin-username=admin",
        "examhelper.auth.admin-password=AdminPass123",
        "examhelper.auth.pbkdf2-iterations=100000",
        "examhelper.auth.csrf-enabled=false",
        "examhelper.invite.required=true"
})
abstract class UploadTestSupport {

    static final long LAST_MODIFIED = 1_700_000_000_000L;
    static final int MIB = UploadTestData.MIB;
    private static final String RUN = Long.toString(System.currentTimeMillis() % 1_000_000L);
    private static final AtomicInteger SEQ = new AtomicInteger();


    @Autowired
    MockMvc mvc;

    @Autowired
    Db db;

    @Autowired
    InviteService invites;

    @Autowired
    UploadStorage storage;

    @Autowired
    IngestService ingest;

    String newUserCookie(String prefix) throws Exception {
        String adminId = db.getUserByUsername("admin").id();
        String code = invites.generate(adminId, 1).codes().get(0);
        String username = "u" + RUN + SEQ.incrementAndGet() + prefix;
        String body = "{\"username\":\"" + username + "\",\"password\":\"Passw0rd!\""
                + ",\"displayName\":\"" + prefix + "\",\"inviteCode\":\"" + code + "\"}";
        MockHttpServletResponse response = mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andReturn().getResponse();
        assertEquals(201, response.getStatus(), "注册失败: "
                + response.getContentAsString(StandardCharsets.UTF_8));
        Cookie cookie = response.getCookie("EH_SESSION");
        assertEquals(true, cookie != null, "注册应下发 EH_SESSION Cookie");
        return cookie.getValue();
    }

    String createCourse(String cookie, String name) throws Exception {
        String body = mvc.perform(post("/api/courses").cookie(cookieOf(cookie))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\",\"type\":\"HARD\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return Json.MAPPER.readTree(body).path("id").asText();
    }

    String login(String username, String password) throws Exception {
        MockHttpServletResponse response = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\""
                                + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse();
        Cookie cookie = response.getCookie("EH_SESSION");
        assertEquals(true, cookie != null, "登录应下发 EH_SESSION Cookie");
        return cookie.getValue();
    }

    static Cookie cookieOf(String token) {
        return new Cookie("EH_SESSION", token);
    }

    String sessionBody(String fileName, long fileSize, long lastModified, int chunkSize,
                       int totalChunks, UUID token) {
        return "{\"fileName\":\"" + fileName + "\",\"fileSize\":" + fileSize
                + ",\"lastModified\":" + lastModified + ",\"chunkSize\":" + chunkSize
                + ",\"totalChunks\":" + totalChunks
                + ",\"clientToken\":" + (token == null ? "null" : "\"" + token + "\"") + "}";
    }

    JsonNodeResult createSession(String cookie, String courseId, String fileName, long fileSize,
                                 int chunkSize, int totalChunks, UUID token) throws Exception {
        MvcResult result = mvc.perform(post("/api/courses/{c}/upload-sessions", courseId)
                        .cookie(cookieOf(cookie))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(sessionBody(fileName, fileSize, LAST_MODIFIED, chunkSize,
                                totalChunks, token)))
                .andReturn();
        return new JsonNodeResult(result.getResponse().getStatus(),
                result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    JsonNodeResult createSession(String cookie, String courseId, String fileName, long fileSize,
                                 int chunkSize, int totalChunks) throws Exception {
        return createSession(cookie, courseId, fileName, fileSize, chunkSize, totalChunks,
                UUID.randomUUID());
    }

    JsonNodeResult postAction(String cookie, String courseId, String uploadId,
                             String action) throws Exception {
        MvcResult result = mvc.perform(
                        org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                                .post("/api/courses/{c}/upload-sessions/{u}/" + action,
                                        courseId, uploadId)
                                .cookie(cookieOf(cookie))
                                .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andReturn();
        return new JsonNodeResult(result.getResponse().getStatus(),
                result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    JsonNodeResult complete(String cookie, String courseId, String uploadId) throws Exception {
        return postAction(cookie, courseId, uploadId, "complete");
    }

    JsonNodeResult detail(String cookie, String courseId, String uploadId) throws Exception {
        MvcResult result = mvc.perform(get("/api/courses/{c}/upload-sessions/{u}", courseId,
                        uploadId).cookie(cookieOf(cookie)))
                .andReturn();
        return new JsonNodeResult(result.getResponse().getStatus(),
                result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    JsonNodeResult listSessions(String cookie, String courseId) throws Exception {
        MvcResult result = mvc.perform(get("/api/courses/{c}/upload-sessions", courseId)
                        .param("active", "true").cookie(cookieOf(cookie)))
                .andReturn();
        return new JsonNodeResult(result.getResponse().getStatus(),
                result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    JsonNodeResult putChunk(String cookie, String courseId, String uploadId, int index,
                            byte[] data, String clientSha) throws Exception {
        MockHttpServletRequestBuilder builder = put(
                "/api/courses/{c}/upload-sessions/{u}/chunks/{i}", courseId, uploadId, index)
                .cookie(cookieOf(cookie))
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .content(data);
        if (clientSha != null) {
            builder.header("X-Chunk-SHA256", clientSha);
        }
        MvcResult result = mvc.perform(builder).andReturn();
        return new JsonNodeResult(result.getResponse().getStatus(),
                result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    void putAllChunks(String cookie, String courseId, String uploadId, byte[] data,
                      int chunkSize) throws Exception {
        int index = 0;
        for (int from = 0; from < data.length; from += chunkSize, index++) {
            int to = Math.min(data.length, from + chunkSize);
            JsonNodeResult ack = putChunk(cookie, courseId, uploadId, index,
                    java.util.Arrays.copyOfRange(data, from, to), null);
            assertEquals(200, ack.status(), ack.body());
        }
    }

    JsonNodeResult uploadLiteralZip(String cookie, String courseId, String fileName, byte[] zip)
            throws Exception {
        MvcResult result = mvc.perform(multipart("/api/courses/{c}/upload", courseId)
                        .file(new MockMultipartFile("file", fileName, "application/zip", zip))
                        .cookie(cookieOf(cookie)))
                .andReturn();
        return new JsonNodeResult(result.getResponse().getStatus(),
                result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    void awaitImportDone(String cookie, String courseId) throws Exception {
        awaitImportDone(cookie, courseId, 60_000);
    }

    void awaitImportDone(String cookie, String courseId, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        String last = "";
        while (System.currentTimeMillis() < deadline) {
            String body = mvc.perform(get("/api/courses/{c}/import-status", courseId)
                            .cookie(cookieOf(cookie)))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            String state = Json.MAPPER.readTree(body).path("status").asText();
            if ("DONE".equals(state)) {
                return;
            }
            assertEquals(false, "FAILED".equals(state), "导入失败: " + body);
            last = state;
            Thread.sleep(100);
        }
        throw new AssertionError("等待导入完成超时，最后状态: " + last);
    }

    List<DocumentRow> documents(String courseId) {
        return db.listDocuments(courseId);
    }

    long queryLong(String sql, Object... args) throws Exception {
        try (Connection conn = DriverManager.getConnection(
                "jdbc:sqlite:" + dataDir().resolve("examhelper.db").toAbsolutePath());
             PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    void executeSql(String sql) throws Exception {
        try (Connection conn = DriverManager.getConnection(
                "jdbc:sqlite:" + dataDir().resolve("examhelper.db").toAbsolutePath());
             Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    Path dataDir() {
        return Path.of("target/test-data/upload");
    }

    void seedOwnedCourse(String courseId, String ownerId) {
        db.insertCourse(new Course(courseId, "测试课程-" + courseId, "HARD",
                System.currentTimeMillis()), ownerId);
    }

    record JsonNodeResult(int status, String body) {
        com.fasterxml.jackson.databind.JsonNode json() throws Exception {
            return Json.MAPPER.readTree(body);
        }

        String text(String field) throws Exception {
            return json().path(field).asText();
        }
    }

    JsonNodeResult perform(MockHttpServletRequestBuilder builder) throws Exception {
        MvcResult result = mvc.perform(builder).andReturn();
        return new JsonNodeResult(result.getResponse().getStatus(),
                result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    // ---------------- 测试资料 ----------------

    static byte[] randomBytes(int size, long seed) {
        return UploadTestData.randomBytes(size, seed);
    }

    static byte[] zeroBytes(int size) {
        return UploadTestData.zeroBytes(size);
    }

    static byte[] zip(Map<String, byte[]> entries) throws IOException {
        return UploadTestData.zip(entries);
    }

    static byte[] docx(String... paragraphs) throws IOException {
        return UploadTestData.docx(paragraphs);
    }

    static byte[] smallValidZip() throws IOException {
        return UploadTestData.smallValidZip();
    }

    static byte[] mixedZip() throws IOException {
        return UploadTestData.mixedZip();
    }

    static byte[] manyDocxZip(int count) throws IOException {
        return UploadTestData.manyDocxZip(count);
    }

    static String sha256(byte[] data) {
        return UploadTestData.sha256(data);
    }
}