package com.examhelper.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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

/** 默认配置下免邀请码直接注册与会话隔离。 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "examhelper.data-dir=target/test-data/open-register",
        "examhelper.import-roots=",
        "examhelper.llm.api-key=",
        "examhelper.auth.enabled=true",
        "examhelper.auth.pbkdf2-iterations=100000",
        "examhelper.auth.csrf-enabled=false"
})
class OpenRegisterFlowTest {

    private static final String RUN = Long.toString(System.currentTimeMillis() % 1_000_000L);

    @Autowired
    MockMvc mvc;

    @Autowired
    Db db;

    @Test
    void registersDirectlyWithoutInviteCodeUnderDefaultConfig() throws Exception {
        String username = "open_" + RUN;
        MockHttpServletResponse response = mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username
                                + "\",\"password\":\"Passw0rd!\",\"displayName\":\"自由注册同学\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse();

        Cookie session = response.getCookie("EH_SESSION");
        assertNotNull(session, "注册后应直接下发会话 Cookie");
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertFalse(body.contains("password"));

        String meBody = mvc.perform(get("/api/auth/me").cookie(session))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals(username, Json.MAPPER.readTree(meBody).path("user").path("username").asText());
        assertEquals(null, db.getUserByUsername(username).inviteCode());
    }
}
