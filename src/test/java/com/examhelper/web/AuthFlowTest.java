package com.examhelper.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.examhelper.auth.InviteService;
import com.examhelper.model.Models.Course;
import com.examhelper.store.Db;
import com.examhelper.util.Json;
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

/** 认证主链路：401、注册登录、邀请码一次性、失败锁定、归属校验、管理员可见 legacy。 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "examhelper.data-dir=target/test-data/auth",
        "examhelper.import-roots=",
        "examhelper.llm.api-key=",
        "examhelper.auth.enabled=true",
        "examhelper.auth.admin-username=admin",
        "examhelper.auth.admin-password=AdminPass123",
        "examhelper.auth.pbkdf2-iterations=100000",
        "examhelper.auth.csrf-enabled=false",
        "examhelper.invite.required=true",
        "examhelper.invite.default-bonus-tokens=50000"
})
class AuthFlowTest {

    private static final String RUN = Long.toString(System.currentTimeMillis() % 1_000_000L);

    @Autowired
    MockMvc mvc;

    @Autowired
    Db db;

    @Autowired
    InviteService invites;

    @Test
    void unauthenticatedRequestReturns401() throws Exception {
        mvc.perform(get("/api/courses"))
                .andExpect(status().isUnauthorized());
        String body = mvc.perform(get("/api/courses"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals("UNAUTHENTICATED", Json.MAPPER.readTree(body).path("code").asText());
    }

    @Test
    void registerLoginAndOwnershipIsolation() throws Exception {
        String adminId = db.getUserByUsername("admin").id();
        String code = invites.generate(adminId, 1).codes().get(0);

        MockHttpServletResponse registered = register(u("student01"), "Passw0rd!", "小明", code);
        String cookie = cookieOf(registered);
        assertTrue(registered.getHeader("Set-Cookie").contains("HttpOnly"), "Cookie 必须 HttpOnly");
        assertTrue(registered.getHeader("Set-Cookie").contains("SameSite=Lax"), "Cookie 必须 SameSite=Lax");
        String body = registered.getContentAsString(StandardCharsets.UTF_8);
        assertFalse(body.contains("password"), "响应不得包含密码字段： " + body);
        assertFalse(body.contains("hash"), "响应不得包含哈希字段： " + body);

        String courseId = createCourse(cookie, "学生一的课程");
        String owner = db.getCourseOwner(courseId);
        assertNotNull(owner);
        assertTrue(owner.startsWith("u_"), "课程应绑定创建者");

        String otherCode = invites.generate(adminId, 1).codes().get(0);
        String otherCookie = cookieOf(register(u("student02"), "Passw0rd!", "小红", otherCode));

        mvc.perform(get("/api/courses/{id}/stats", courseId).cookie(cookieOf(cookie)))
                .andExpect(status().isOk());
        mvc.perform(get("/api/courses/{id}/stats", courseId).cookie(cookieOf(otherCookie)))
                .andExpect(status().isNotFound());

        assertEquals(0, db.getUserByUsername(u("student01")).bonusTokens(),
                "邀请码不得增加用户 bonus");
        String quota = mvc.perform(get("/api/me/quota").cookie(cookieOf(cookie)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long effective = Json.MAPPER.readTree(quota).path("effectiveDailyLimit").asLong();
        long global = Json.MAPPER.readTree(quota).path("globalDailyLimit").asLong();
        long bonus = Json.MAPPER.readTree(quota).path("bonusTokens").asLong();
        assertEquals(0, bonus, "额度响应中的 bonus 应为 0");
        assertEquals(global, effective, "有效日额度仅等于基础日额度");
        assertTrue(effective > 0, "默认基础额度应大于 0");
    }

    @Test
    void inviteCanOnlyBeRedeemedOnce() throws Exception {
        String adminId = db.getUserByUsername("admin").id();
        String code = invites.generate(adminId, 1).codes().get(0);
        register(u("student03"), "Passw0rd!", "小刚", code);

        MockHttpServletResponse second = mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerBody(u("student04"), "Passw0rd!", "小李", code)))
                .andExpect(status().isBadRequest())
                .andReturn().getResponse();
        assertEquals("INVITE_INVALID",
                Json.MAPPER.readTree(second.getContentAsString(StandardCharsets.UTF_8))
                        .path("code").asText());
    }

    @Test
    void loggedInRedeemEndpointIsRemoved() throws Exception {
        String adminId = db.getUserByUsername("admin").id();
        String code = invites.generate(adminId, 1).codes().get(0);
        String userCookie = cookieOf(register(u("student08"), "Passw0rd!", "小陈", code));
        String unused = invites.generate(adminId, 1).codes().get(0);

        mvc.perform(post("/api/invites/redeem")
                        .cookie(cookieOf(userCookie))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"inviteCode\":\"" + unused + "\"}"))
                .andExpect(status().isNotFound());
        assertEquals("UNUSED", db.getInvite(unused).status(),
                "历史兑换端点不得消耗邀请码");
        assertEquals(0, db.getUserByUsername(u("student08")).bonusTokens(),
                "历史兑换端点不得改变额度");
    }

    @Test
    void fiveFailuresLockAccount() throws Exception {
        String adminId = db.getUserByUsername("admin").id();
        String code = invites.generate(adminId, 1).codes().get(0);
        String username = u("student05");
        register(username, "Passw0rd!", "小周", code);

        for (int i = 0; i < 5; i++) {
            mvc.perform(post("/api/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"username\":\"" + username + "\",\"password\":\"WrongPass1\"}"))
                    .andExpect(status().isUnauthorized());
        }
        MockHttpServletResponse locked = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"Passw0rd!\"}"))
                .andExpect(status().isTooManyRequests())
                .andReturn().getResponse();
        assertEquals("RATE_LIMITED",
                Json.MAPPER.readTree(locked.getContentAsString(StandardCharsets.UTF_8))
                        .path("code").asText());
    }

    @Test
    void adminSeesLegacyCoursesButStudentDoesNot() throws Exception {
        Course legacy = new Course(Json.id(), "历史演示课程", "HARD", System.currentTimeMillis());
        db.insertCourse(legacy);

        String adminCookie = login("admin", "AdminPass123");
        String adminBody = mvc.perform(get("/api/courses").cookie(cookieOf(adminCookie)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(adminBody.contains(legacy.id()), "管理员应能看到 legacy 课程");

        String adminId = db.getUserByUsername("admin").id();
        String code = invites.generate(adminId, 1).codes().get(0);
        String studentCookie = cookieOf(register(u("student06"), "Passw0rd!", "小吴", code));
        mvc.perform(get("/api/courses/{id}/stats", legacy.id()).cookie(cookieOf(studentCookie)))
                .andExpect(status().isNotFound());
    }

    @Test
    void logoutInvalidatesSession() throws Exception {
        String adminId = db.getUserByUsername("admin").id();
        String code = invites.generate(adminId, 1).codes().get(0);
        String token = cookieOf(register(u("student07"), "Passw0rd!", "小郑", code));
        mvc.perform(get("/api/auth/me").cookie(cookieOf(token))).andExpect(status().isOk());
        mvc.perform(post("/api/auth/logout").cookie(cookieOf(token))).andExpect(status().isOk());
        mvc.perform(get("/api/auth/me").cookie(cookieOf(token))).andExpect(status().isUnauthorized());
    }

    private static String u(String base) {
        return base + "_" + RUN;
    }

    private MockHttpServletResponse register(String username, String password,
                                             String displayName, String inviteCode)
            throws Exception {
        return mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerBody(username, password, displayName, inviteCode)))
                .andExpect(status().isCreated())
                .andReturn().getResponse();
    }

    private String login(String username, String password) throws Exception {
        MockHttpServletResponse response = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\""
                                + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse();
        return cookieOf(response);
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

    private static String cookieOf(MockHttpServletResponse response) {
        Cookie cookie = response.getCookie("EH_SESSION");
        assertNotNull(cookie, "应下发 EH_SESSION Cookie");
        return cookie.getValue();
    }

    private static Cookie cookieOf(String token) {
        return new Cookie("EH_SESSION", token);
    }

    private static String registerBody(String username, String password,
                                       String displayName, String inviteCode) {
        return "{\"username\":\"" + username + "\",\"password\":\"" + password
                + "\",\"displayName\":\"" + displayName + "\",\"inviteCode\":\""
                + inviteCode + "\"}";
    }
}