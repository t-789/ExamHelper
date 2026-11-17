package com.examhelper.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.util.Json;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** 桩自检：请求感知内容、并发屏障、序列 usage 与请求体记录。 */
class StubLlmServerConcurrencyTest {

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Test
    void twoRequestsCanBeInFlightAtTheSameTime() throws Exception {
        try (StubLlmServer stub = new StubLlmServer().requestAware().barrier(2, 5000)) {
            ExecutorService clients = Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(r, "stub-self-test");
                t.setDaemon(true);
                return t;
            });
            try {
                Future<String> first = clients.submit(() -> post(stub,
                        requestJson(INDEXER_SYSTEM, indexerUser("k1"))));
                Future<String> second = clients.submit(() -> post(stub,
                        requestJson(INDEXER_SYSTEM, indexerUser("k2"))));

                String firstReply = first.get(15, TimeUnit.SECONDS);
                String secondReply = second.get(15, TimeUnit.SECONDS);

                assertTrue(firstReply.contains("k1"), "第一个响应应感知自己的 chunkId");
                assertTrue(secondReply.contains("k2"), "第二个响应应感知自己的 chunkId");
                assertEquals(2, stub.calls());
                assertTrue(stub.maxConcurrent() >= 2,
                        "两个请求应同时在途，实际峰值=" + stub.maxConcurrent());
                assertEquals(0, stub.barrierTimeouts(), "并发屏障不应超时");
                assertEquals(2, stub.requestBodies(StubLlmServer.AgentKind.INDEXER).size(),
                        "两个 Indexer 请求体都应被记录");
            } finally {
                clients.shutdownNow();
            }
        }
    }

    @Test
    void indexerReplyUsesInputChunkIdsAndValidPriority() throws Exception {
        try (StubLlmServer stub = new StubLlmServer().requestAware()) {
            String reply = post(stub,
                    requestJson(INDEXER_SYSTEM, indexerUser("c-alpha", "c-beta")));
            JsonNode items = Json.MAPPER.readTree(contentOf(reply)).path("items");

            assertEquals(2, items.size(), "应按输入 chunkId 返回两条 items");
            Set<String> ids = new LinkedHashSet<>();
            for (JsonNode item : items) {
                ids.add(item.path("chunkId").asText());
                assertTrue(List.of("必会", "常考", "了解", "查表定位")
                        .contains(item.path("priority").asText()), "priority 必须合法");
                assertFalse(item.path("summary").asText().isBlank(), "summary 不应为空");
            }
            assertEquals(Set.of("c-alpha", "c-beta"), ids);
        }
    }

    @Test
    void writerReplyHasHtmlMemoryAndCitationsFromInput() throws Exception {
        try (StubLlmServer stub = new StubLlmServer().requestAware()) {
            String reply = post(stub, requestJson(WRITER_SYSTEM,
                    "本章：第一章\n材料：\n[S1] 《a.pptx》第 1 张\n内容一\n[S2] 《b.pptx》第 2 张\n内容二\n"));
            JsonNode content = Json.MAPPER.readTree(contentOf(reply));

            assertTrue(content.path("html").asText().startsWith("<h2>"), "html 应从 h2 开始");
            assertFalse(content.path("memory").asText().isBlank(), "memory 不应为空");
            assertEquals(2, content.path("citations").size(), "citations 应来自输入材料");
            assertEquals("S1", content.path("citations").get(0).asText());
            assertEquals("S2", content.path("citations").get(1).asText());
            assertTrue(content.path("practices").isArray());
            assertEquals(0, content.path("practices").size());
        }
    }

    @Test
    void writerPracticeSequenceAndPhysicalFailuresAreDeterministic() throws Exception {
        String bank = "[{\"stem\":\"题库题\",\"answer\":\"答案\",\"analysis\":\"解析\","
                + "\"sourceKind\":\"BANK\",\"bankCategory\":\"EXAM\",\"processing\":\"ORIGINAL\","
                + "\"answerOrigin\":\"SOURCE\",\"pSlots\":[\"P1\"],\"sSlots\":[],"
                + "\"identityText\":\"题库题\"}]";
        String invalidSelf = "[{\"stem\":\"伪造题\",\"answer\":\"答案\",\"analysis\":\"解析\","
                + "\"sourceKind\":\"SELF\",\"bankCategory\":\"EXAM\",\"processing\":\"ORIGINAL\","
                + "\"answerOrigin\":\"MODEL_DERIVED\",\"pSlots\":[],\"sSlots\":[\"S1\"],"
                + "\"identityText\":\"伪造题\"}]";
        try (StubLlmServer stub = new StubLlmServer().requestAware()
                .writerPracticesSequence(bank, invalidSelf)
                .finishReasonSequence("stop", "length")) {
            JsonNode first = Json.MAPPER.readTree(post(stub, requestJson(WRITER_SYSTEM, "[S1] [P1]")));
            JsonNode second = Json.MAPPER.readTree(post(stub, requestJson(WRITER_SYSTEM, "[S1]")));

            JsonNode firstContent = Json.MAPPER.readTree(contentOf(first.toString()));
            assertEquals("stop", first.path("choices").path(0).path("finish_reason").asText());
            assertEquals("BANK", firstContent.path("practices").path(0).path("sourceKind").asText());
            assertEquals("P1", firstContent.path("practices").path(0).path("pSlots").path(0).asText());
            assertEquals("length", second.path("choices").path(0).path("finish_reason").asText());
            JsonNode secondContent = Json.MAPPER.readTree(contentOf(second.toString()));
            assertEquals("EXAM", secondContent.path("practices").path(0).path("bankCategory").asText());
            assertEquals(2, stub.calls(StubLlmServer.AgentKind.WRITER));
        }
    }

    @Test
    void contextErrorUsesProviderStyleFailure() throws Exception {
        try (StubLlmServer stub = new StubLlmServer().mode(StubLlmServer.Mode.CONTEXT_ERROR)) {
            HttpResponse<String> response = postRaw(stub, requestJson(WRITER_SYSTEM, "过长输入"));

            assertEquals(400, response.statusCode());
            JsonNode error = Json.MAPPER.readTree(response.body()).path("error");
            assertEquals("context_length_exceeded", error.path("code").asText());
            assertEquals(1, stub.calls());
        }
    }

    @Test
    void usageSequenceFollowsCallOrder() throws Exception {
        try (StubLlmServer stub = new StubLlmServer().requestAware()
                .usageSequence(new int[]{11, 2, 3}, new int[]{44, 5, 6})) {
            JsonNode first = Json.MAPPER.readTree(post(stub,
                    requestJson(INDEXER_SYSTEM, indexerUser("k1"))));
            JsonNode second = Json.MAPPER.readTree(post(stub,
                    requestJson(INDEXER_SYSTEM, indexerUser("k2"))));

            assertEquals(11, first.path("usage").path("prompt_tokens").asInt());
            assertEquals(3, first.path("usage").path("completion_tokens").asInt());
            assertEquals(44, second.path("usage").path("prompt_tokens").asInt());
            assertEquals(6, second.path("usage").path("completion_tokens").asInt());
        }
    }

    private static final String INDEXER_SYSTEM = "你是课程资料索引助手。只输出 JSON。";
    private static final String WRITER_SYSTEM = "你是「期末复习指南」编写助手，服务对象是正在备考的大学生。";

    private static String indexerUser(String... chunkIds) {
        StringBuilder sb = new StringBuilder("课程片段如下，请逐条索引：\n");
        for (String chunkId : chunkIds) {
            sb.append("\nchunkId=").append(chunkId)
                    .append("，定位=PAGE 1，标题=第一章\n测试文本内容\n");
        }
        return sb.toString();
    }

    private static String requestJson(String system, String user) throws Exception {
        return "{\"model\":\"stub-model\",\"messages\":["
                + "{\"role\":\"system\",\"content\":" + Json.MAPPER.writeValueAsString(system) + "},"
                + "{\"role\":\"user\",\"content\":" + Json.MAPPER.writeValueAsString(user) + "}]}";
    }

    private static String post(StubLlmServer stub, String body) throws Exception {
        HttpResponse<String> response = postRaw(stub, body);
        assertEquals(200, response.statusCode(), "桩应返回 200");
        return response.body();
    }

    private static HttpResponse<String> postRaw(StubLlmServer stub, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(stub.baseUrl() + "/chat/completions"))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static String contentOf(String responseBody) throws Exception {
        return Json.MAPPER.readTree(responseBody)
                .path("choices").path(0).path("message").path("content").asText();
    }
}