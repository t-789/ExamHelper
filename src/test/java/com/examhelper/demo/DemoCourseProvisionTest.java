package com.examhelper.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.examhelper.util.Json;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** 验证新用户注册后零 token 自动获赠完整示例课程，且多用户之间严格隔离、互删不影响。 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "examhelper.data-dir=target/test-data/demo-provision",
        "examhelper.import-roots=",
        "examhelper.llm.api-key=",
        "examhelper.auth.enabled=true",
        "examhelper.auth.pbkdf2-iterations=100000",
        "examhelper.auth.csrf-enabled=false",
        "examhelper.demo.enabled=true"
})
class DemoCourseProvisionTest {

    private static final String RUN = Long.toString(System.currentTimeMillis() % 1_000_000L);
    private static final Pattern CHUNK_HREF = Pattern.compile("href=\"#src-([a-f0-9]{12})\"");
    private static final Pattern UNIT_HREF = Pattern.compile("href=\"#src-p-([a-f0-9]{12})\"");

    @Autowired
    MockMvc mvc;

    @Test
    void newUsersReceiveIsolatedPrebuiltDemoCourseWithZeroQuotaCost() throws Exception {
        Cookie cookieA = register("demoa_" + RUN, "示例同学A");
        Cookie cookieB = register("demob_" + RUN, "示例同学B");

        // 1. 零额度消耗
        JsonNode quotaA = readJson(mvc.perform(get("/api/me/quota").cookie(cookieA))
                .andExpect(status().isOk()).andReturn().getResponse());
        assertEquals(0L, quotaA.path("usedToday").asLong(), "赠送示例课程不应扣减每日额度");

        // 2. 用户 A 自动拥有 1 门完整示例课程
        JsonNode coursesA = readJson(mvc.perform(get("/api/courses").cookie(cookieA))
                .andExpect(status().isOk()).andReturn().getResponse());
        assertEquals(1, coursesA.size());
        JsonNode entryA = coursesA.get(0);
        String courseIdA = entryA.path("course").path("id").asText();
        assertEquals("概率论与数理统计（公开示例）", entryA.path("course").path("name").asText());
        assertEquals(7, entryA.path("documentCount").asInt());
        assertEquals(88, entryA.path("chunkCount").asInt());
        assertEquals(1, entryA.path("taskCount").asInt());

        // 3. 索引状态 DONE，知识地图包含 3 章
        JsonNode indexStatusA = readJson(mvc.perform(get("/api/courses/{id}/index-status", courseIdA)
                        .cookie(cookieA)).andExpect(status().isOk()).andReturn().getResponse());
        assertEquals("DONE", indexStatusA.path("status").asText());

        JsonNode mapA = readJson(mvc.perform(get("/api/courses/{id}/knowledge-map", courseIdA)
                        .cookie(cookieA)).andExpect(status().isOk()).andReturn().getResponse());
        assertEquals(4, mapA.path("tree").path("chapters").size());
        JsonNode reviewChaptersA = readJson(mvc.perform(get("/api/courses/{id}/review-chapters", courseIdA)
                        .cookie(cookieA)).andExpect(status().isOk()).andReturn().getResponse());
        assertEquals(3, reviewChaptersA.size());

        // 4. 任务 DONE 且含 2 章正文、4 条 traces、3 道题
        JsonNode tasksA = readJson(mvc.perform(get("/api/courses/{id}/tasks", courseIdA)
                        .cookie(cookieA)).andExpect(status().isOk()).andReturn().getResponse());
        assertEquals(1, tasksA.size());
        String taskIdA = tasksA.get(0).path("task").path("id").asText();

        JsonNode taskDetailA = readJson(mvc.perform(get("/api/tasks/{id}", taskIdA)
                        .cookie(cookieA)).andExpect(status().isOk()).andReturn().getResponse());
        assertEquals("DONE", taskDetailA.path("task").path("status").asText());
        assertEquals(2, taskDetailA.path("sections").size());
        assertEquals(4, taskDetailA.path("traces").size());
        assertEquals(3, taskDetailA.path("practices").size());

        // 5. 指南 HTML 可打开且出处锚点可查
        String guideHtmlA = mvc.perform(get("/api/tasks/{id}/guide", taskIdA).cookie(cookieA))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(guideHtmlA.contains("<details class=\"practice-solution\" open>"));
        assertTrue(guideHtmlA.contains("id=\"self-test-toggle\""));

        Matcher chunkMatcher = CHUNK_HREF.matcher(guideHtmlA);
        assertTrue(chunkMatcher.find(), "指南中应包含文本切片出处锚点");
        String chunkIdA = chunkMatcher.group(1);

        Matcher unitMatcher = UNIT_HREF.matcher(guideHtmlA);
        assertTrue(unitMatcher.find(), "指南中应包含题库原文出处锚点");
        String unitIdA = unitMatcher.group(1);

        mvc.perform(get("/api/chunks/{id}", chunkIdA).cookie(cookieA)).andExpect(status().isOk());
        mvc.perform(get("/api/question-units/{id}", unitIdA).cookie(cookieA)).andExpect(status().isOk());

        // 6. 用户 B 拥有独立示例课程，且不能访问用户 A 的任何资源
        JsonNode coursesB = readJson(mvc.perform(get("/api/courses").cookie(cookieB))
                .andExpect(status().isOk()).andReturn().getResponse());
        assertEquals(1, coursesB.size());
        String courseIdB = coursesB.get(0).path("course").path("id").asText();
        assertNotEquals(courseIdA, courseIdB, "不同用户的示例课程 ID 必须相互独立");

        mvc.perform(get("/api/courses/{id}/stats", courseIdA).cookie(cookieB)).andExpect(status().isNotFound());
        mvc.perform(get("/api/tasks/{id}", taskIdA).cookie(cookieB)).andExpect(status().isNotFound());
        mvc.perform(get("/api/chunks/{id}", chunkIdA).cookie(cookieB)).andExpect(status().isNotFound());
        mvc.perform(get("/api/question-units/{id}", unitIdA).cookie(cookieB)).andExpect(status().isNotFound());

        // 7. 用户 A 删除自己的示例课程，不影响用户 B
        mvc.perform(delete("/api/courses/{id}", courseIdA).cookie(cookieA))
                .andExpect(status().isOk());
        assertEquals(0, readJson(mvc.perform(get("/api/courses").cookie(cookieA))
                .andExpect(status().isOk()).andReturn().getResponse()).size());

        JsonNode tasksB = readJson(mvc.perform(get("/api/courses/{id}/tasks", courseIdB)
                        .cookie(cookieB)).andExpect(status().isOk()).andReturn().getResponse());
        assertEquals(1, tasksB.size());
        String taskIdB = tasksB.get(0).path("task").path("id").asText();
        mvc.perform(get("/api/tasks/{id}/guide", taskIdB).cookie(cookieB)).andExpect(status().isOk());
    }

    private Cookie register(String username, String displayName) throws Exception {
        MockHttpServletResponse response = mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username
                                + "\",\"password\":\"Passw0rd!\",\"displayName\":\"" + displayName + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse();
        Cookie cookie = response.getCookie("EH_SESSION");
        assertNotNull(cookie);
        return cookie;
    }

    private static JsonNode readJson(MockHttpServletResponse response) throws Exception {
        return Json.MAPPER.readTree(response.getContentAsString(StandardCharsets.UTF_8));
    }
}
