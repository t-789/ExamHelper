package com.examhelper.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.examhelper.util.Json;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** 健康接口回显索引预算与并行度，同时验证 upload 配置可被绑定。 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "examhelper.data-dir=target/test-data/health-config",
        "examhelper.llm.api-key=",
        "examhelper.auth.enabled=true",
        "examhelper.auth.admin-password=",
        "examhelper.llm.mock=false",
        "examhelper.quota.server-daily-token-limit=2000000"
})
class HealthConfigTest {

    @Autowired
    MockMvc mvc;

    @Test
    void healthExposesIndexBudgetAndConcurrency() throws Exception {
        String body = mvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode node = Json.MAPPER.readTree(body);

        assertFalse(node.path("llmAvailable").asBoolean(), "未填 Key 仍应通过进程健康检查");
        assertFalse(node.has("indexTaskTokenBudget"), "单任务预算已移除");
        assertEquals(3, node.path("indexConcurrency").asInt());
        assertEquals(0, node.path("activeIndexCount").asInt());
        assertEquals(0, node.path("indexQueueCount").asInt(), "有界执行器不存在等待队列");
        assertEquals(2_000_000, node.path("serverQuota").path("dailyLimit").asLong());
        assertEquals(0, node.path("serverQuota").path("used").asLong());
    }
}
