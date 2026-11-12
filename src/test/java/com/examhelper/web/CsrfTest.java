package com.examhelper.web;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** 写接口必须携带 X-Requested-With，拒绝跨站表单提交。 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "examhelper.data-dir=target/test-data/csrf",
        "examhelper.import-roots=",
        "examhelper.llm.api-key=",
        "examhelper.auth.enabled=true",
        "examhelper.auth.csrf-enabled=true",
        "examhelper.auth.admin-username=admin",
        "examhelper.auth.admin-password=AdminPass123",
        "examhelper.auth.pbkdf2-iterations=100000",
        "examhelper.invite.required=false"
})
class CsrfTest {

    @Autowired
    MockMvc mvc;

    @Test
    void writeWithoutCsrfHeaderIsForbidden() throws Exception {
        String token = login();
        mvc.perform(post("/api/courses")
                        .cookie(new Cookie("EH_SESSION", token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"无头课程\",\"type\":\"HARD\"}"))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/courses")
                        .cookie(new Cookie("EH_SESSION", token))
                        .header("X-Requested-With", "XMLHttpRequest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"带头课程\",\"type\":\"HARD\"}"))
                .andExpect(status().isOk());
    }

    private String login() throws Exception {
        MockHttpServletResponse response = mvc.perform(post("/api/auth/login")
                        .header("X-Requested-With", "XMLHttpRequest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"AdminPass123\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse();
        assertNotNull(response.getCookie("EH_SESSION"));
        return response.getCookie("EH_SESSION").getValue();
    }
}