package com.examhelper.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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

/** 管理员闭环：越权 403、用户列表脱敏、改额、停用、发码、重置与审计。 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "examhelper.data-dir=target/test-data/admin",
        "examhelper.import-roots=",
        "examhelper.llm.api-key=",
        "examhelper.auth.enabled=true",
        "examhelper.auth.admin-username=admin",
        "examhelper.auth.admin-password=AdminPass123",
        "examhelper.auth.pbkdf2-iterations=100000",
        "examhelper.auth.csrf-enabled=false",
        "examhelper.invite.required=true"
})
class AdminFlowTest {

    private static final String RUN = Long.toString(System.currentTimeMillis() % 1_000_000L);

    @Autowired
    MockMvc mvc;

    @Test
    void userCannotAccessAdminApi() throws Exception {
        String code = issueCode(adminCookie(), 1).get(0);
        String userCookie = register("adminuser01", code);
        mvc.perform(get("/api/admin/users").cookie(cookieOf(userCookie)))
                .andExpect(status().isForbidden());
    }

    @Test
    void userListIsMaskedAndBudgetCanBeSet() throws Exception {
        String admin = adminCookie();
        String code = issueCode(admin, 1).get(0);
        String userCookie = register("adminuser02", code);
        String userId = me(userCookie).path("id").asText();

        String listBody = mvc.perform(get("/api/admin/users").param("q", "adminuser02")
                        .cookie(cookieOf(admin)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertFalse(listBody.contains("password"), "列表不得包含密码");
        assertFalse(listBody.contains("hash"), "列表不得包含哈希");
        assertFalse(listBody.contains("session"), "列表不得包含会话");

        mvc.perform(put("/api/admin/users/{id}/budget", userId)
                        .cookie(cookieOf(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"dailyBudgetTokens\":-1}"))
                .andExpect(status().isBadRequest());

        String updated = mvc.perform(put("/api/admin/users/{id}/budget", userId)
                        .cookie(cookieOf(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"dailyBudgetTokens\":1000}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode node = Json.MAPPER.readTree(updated);
        assertEquals(1000, node.path("dailyBudgetTokens").asLong());
        assertEquals(1000, node.path("effectiveDailyLimit").asLong(),
                "有效日额度仅等于管理员设置的基础额度");
    }

    @Test
    void disableUserRevokesImmediately() throws Exception {
        String admin = adminCookie();
        String code = issueCode(admin, 1).get(0);
        String userCookie = register("adminuser03", code);
        String userId = me(userCookie).path("id").asText();

        mvc.perform(patch("/api/admin/users/{id}/status", userId)
                        .cookie(cookieOf(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"DISABLED\"}"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/auth/me").cookie(cookieOf(userCookie)))
                .andExpect(status().isForbidden());

        mvc.perform(patch("/api/admin/users/{id}/status", userId)
                        .cookie(cookieOf(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACTIVE\"}"))
                .andExpect(status().isOk());
    }

    @Test
    void issueInvitesAndResetQuotaWritesAudit() throws Exception {
        String admin = adminCookie();
        String code = issueCode(admin, 1).get(0);
        String userCookie = register("adminuser04", code);
        String userId = me(userCookie).path("id").asText();

        String reset = mvc.perform(post("/api/admin/users/{id}/quota/reset", userId)
                        .cookie(cookieOf(admin)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals(0, Json.MAPPER.readTree(reset).path("usedToday").asLong());

        String audit = mvc.perform(get("/api/admin/audit").cookie(cookieOf(admin)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode items = Json.MAPPER.readTree(audit).path("items");
        boolean hasReset = false;
        boolean hasCreate = false;
        for (JsonNode item : items) {
            String action = item.path("action").asText();
            if ("USER_QUOTA_RESET".equals(action)) hasReset = true;
            if ("INVITE_CREATE".equals(action)) hasCreate = true;
            assertFalse(item.path("detail").asText().contains(code),
                    "审计不得包含完整邀请码");
        }
        assertTrue(hasReset, "应有重置审计");
        assertTrue(hasCreate, "应有发码审计");
    }

    @Test
    void generatedCodesHaveValidFormat() throws Exception {
        java.util.List<String> codes = issueCode(adminCookie(), 5);
        assertEquals(5, codes.size());
        for (String code : codes) {
            assertTrue(code.matches("^(?=.*[A-Z])(?=.*[0-9])[A-Z0-9]{8}$"), "格式不合法：" + code);
        }
    }

    private java.util.List<String> issueCode(String adminCookie, int count) throws Exception {
        String body = mvc.perform(post("/api/admin/invites")
                        .cookie(cookieOf(adminCookie))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"count\":" + count + "}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode response = Json.MAPPER.readTree(body);
        assertFalse(response.has("bonusTokens"), "发码响应不得包含奖励额度");
        assertFalse(response.has("expiresAt"), "发码响应不得包含有效期");
        java.util.List<String> codes = new java.util.ArrayList<>();
        for (JsonNode node : response.path("codes")) {
            codes.add(node.asText());
        }
        return codes;
    }

    private String register(String base, String inviteCode) throws Exception {
        String username = base + "_" + RUN;
        MockHttpServletResponse response = mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"Passw0rd!\","
                                + "\"displayName\":\"测试用户\",\"inviteCode\":\""
                                + inviteCode + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse();
        Cookie cookie = response.getCookie("EH_SESSION");
        assertNotNull(cookie);
        return cookie.getValue();
    }

    private String adminCookie() throws Exception {
        MockHttpServletResponse response = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"AdminPass123\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse();
        return response.getCookie("EH_SESSION").getValue();
    }

    private JsonNode me(String token) throws Exception {
        String body = mvc.perform(get("/api/auth/me").cookie(cookieOf(token)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return Json.MAPPER.readTree(body).path("user");
    }

    private static Cookie cookieOf(String token) {
        return new Cookie("EH_SESSION", token);
    }
}