package com.examhelper.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 测试用 OpenAI 兼容 stub：JDK 内置 HttpServer，无外部依赖。
 * 支持 OK / 429 / 5xx / 非法 JSON 四种响应模式，可注入延迟。
 */
public final class StubLlmServer implements AutoCloseable {

    public enum Mode {
        OK, RATE_LIMIT, SERVER_ERROR, INVALID_JSON
    }

    private final HttpServer server;
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicInteger promptTokens = new AtomicInteger(100);
    private final AtomicInteger cacheHitTokens = new AtomicInteger(60);
    private final AtomicInteger completionTokens = new AtomicInteger(20);
    private volatile Mode mode = Mode.OK;
    private volatile String content = "{\"html\":\"<h2>测试章节</h2><p>内容 [S1]</p>\",\"memory\":\"测试记忆\"}";
    private volatile List<String> contentSequence = List.of();
    private final AtomicInteger sequenceIndex = new AtomicInteger();
    private final List<String> requestBodies = Collections.synchronizedList(new ArrayList<>());
    private volatile long delayMs;

    public StubLlmServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", this::handle);
        server.setExecutor(null);
        server.start();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    public int calls() {
        return calls.get();
    }

    public StubLlmServer mode(Mode mode) {
        this.mode = mode;
        return this;
    }

    public StubLlmServer content(String content) {
        this.content = content;
        return this;
    }

    /** 按调用顺序返回不同内容，越界后重复最后一条。 */
    public StubLlmServer contentSequence(String... contents) {
        this.contentSequence = List.of(contents);
        this.sequenceIndex.set(0);
        return this;
    }

    /** 按顺序记录每次请求体，便于断言"只送本章材料"。 */
    public List<String> requestBodies() {
        return new ArrayList<>(requestBodies);
    }

    public StubLlmServer delayMs(long delayMs) {
        this.delayMs = delayMs;
        return this;
    }

    public StubLlmServer usage(int prompt, int cacheHit, int completion) {
        promptTokens.set(prompt);
        cacheHitTokens.set(cacheHit);
        completionTokens.set(completion);
        return this;
    }

    private void handle(HttpExchange exchange) throws IOException {
        calls.incrementAndGet();
        String request = "";
        try (InputStream in = exchange.getRequestBody()) {
            request = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            requestBodies.add(request);
        }
        if (delayMs > 0) {
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        Mode current = mode;
        if (current == Mode.RATE_LIMIT) {
            respond(exchange, 429, "{\"error\":{\"message\":\"rate limited\"}}");
            return;
        }
        if (current == Mode.SERVER_ERROR) {
            respond(exchange, 500, "{\"error\":{\"message\":\"server error\"}}");
            return;
        }
        if (current == Mode.INVALID_JSON) {
            respond(exchange, 200, "not-a-json");
            return;
        }
        String reply = contentSequence.isEmpty()
                ? content
                : contentSequence.get(Math.min(sequenceIndex.getAndIncrement(),
                        contentSequence.size() - 1));
        String body = "{\"id\":\"stub\",\"model\":\"stub-model\",\"choices\":[{\"index\":0,\"message\":"
                + "{\"role\":\"assistant\",\"content\":" + quote(reply) + "},\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":" + promptTokens.get()
                + ",\"prompt_cache_hit_tokens\":" + cacheHitTokens.get()
                + ",\"completion_tokens\":" + completionTokens.get() + "}}";
        respond(exchange, 200, body);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json;charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String quote(String value) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}