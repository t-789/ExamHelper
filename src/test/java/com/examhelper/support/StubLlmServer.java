package com.examhelper.support;

import com.examhelper.util.Json;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 测试用 OpenAI 兼容 stub：JDK 内置 HttpServer，无外部依赖。
 * 支持 OK / 429 / 5xx / 非法 JSON 四种响应模式；默认可有界并发处理请求，
 * 可注入延迟、按调用序列设置 usage/延迟、用 CyclicBarrier 让两个请求同时在途。
 * 启用 {@link #requestAware()} 后按 Indexer/Writer 请求内容返回合法响应。
 */
public final class StubLlmServer implements AutoCloseable {

    public enum Mode {
        OK, RATE_LIMIT, SERVER_ERROR, INVALID_JSON
    }

    public enum AgentKind {
        INDEXER, WRITER, REVIEWER, OTHER
    }

    public record RecordedRequest(long seq, AgentKind kind, String body) {
    }

    private static final int DEFAULT_CONCURRENCY = 8;
    private static final Pattern CHUNK_ID = Pattern.compile("chunkId=([^\\s，,]+)");
    private static final Pattern SLOT_ID = Pattern.compile("\\[S(\\d+)]");

    private final HttpServer server;
    private final ExecutorService executor;
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicInteger callSeq = new AtomicInteger();
    private final AtomicInteger promptTokens = new AtomicInteger(100);
    private final AtomicInteger cacheHitTokens = new AtomicInteger(60);
    private final AtomicInteger completionTokens = new AtomicInteger(20);
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger maxConcurrent = new AtomicInteger();
    private final AtomicInteger barrierTimeouts = new AtomicInteger();
    private volatile Mode mode = Mode.OK;
    private volatile String content = "{\"html\":\"<h2>测试章节</h2><p>内容 [S1]</p>\",\"memory\":\"测试记忆\"}";
    private volatile boolean contentExplicit;
    private volatile boolean requestAware;
    private volatile List<String> contentSequence = List.of();
    private final AtomicInteger sequenceIndex = new AtomicInteger();
    private final List<String> requestBodies = Collections.synchronizedList(new ArrayList<>());
    private final List<RecordedRequest> requests = Collections.synchronizedList(new ArrayList<>());
    private volatile long delayMs;
    private volatile long[] delaySequence = new long[0];
    private volatile Map<AgentKind, Long> kindDelays = Map.of();
    private volatile List<int[]> usageSequence = List.of();
    private final AtomicInteger usageIndex = new AtomicInteger();
    private volatile CyclicBarrier barrier;
    private volatile long barrierTimeoutMs = 10_000;

    public StubLlmServer() throws IOException {
        this(DEFAULT_CONCURRENCY);
    }

    /** concurrency 为桩自身最大并发处理数，避免测试把应用并行误判为串行。 */
    public StubLlmServer(int concurrency) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", this::handle);
        executor = Executors.newFixedThreadPool(Math.max(2, concurrency), r -> {
            Thread t = new Thread(r, "stub-llm");
            t.setDaemon(true);
            return t;
        });
        server.setExecutor(executor);
        server.start();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    public int calls() {
        return calls.get();
    }

    /** 按调用方类型统计请求次数，便于验证索引与生成并行推进。 */
    public int calls(AgentKind kind) {
        int count = 0;
        for (RecordedRequest request : recordedRequests()) {
            if (request.kind() == kind) {
                count++;
            }
        }
        return count;
    }

    public StubLlmServer mode(Mode mode) {
        this.mode = mode;
        return this;
    }

    public StubLlmServer content(String content) {
        this.content = content;
        this.contentExplicit = true;
        return this;
    }

    /** 按调用顺序返回不同内容，越界后重复最后一条。 */
    public StubLlmServer contentSequence(String... contents) {
        this.contentSequence = List.of(contents);
        this.contentExplicit = true;
        this.sequenceIndex.set(0);
        return this;
    }

    /** Indexer 按输入 chunkId 返回合法 items；Writer 返回合法 html/memory/citations。 */
    public StubLlmServer requestAware() {
        this.requestAware = true;
        return this;
    }

    public StubLlmServer requestAware(boolean enabled) {
        this.requestAware = enabled;
        return this;
    }

    /** 按顺序记录每次请求体，便于断言"只送本章材料"。 */
    public List<String> requestBodies() {
        return new ArrayList<>(requestBodies);
    }

    /** 记录请求体与识别出的调用方类型，供 chunkId 去重/并发断言。 */
    public List<RecordedRequest> recordedRequests() {
        synchronized (requests) {
            return List.copyOf(requests);
        }
    }

    public List<String> requestBodies(AgentKind kind) {
        List<String> bodies = new ArrayList<>();
        for (RecordedRequest request : recordedRequests()) {
            if (request.kind() == kind) {
                bodies.add(request.body());
            }
        }
        return bodies;
    }

    public StubLlmServer delayMs(long delayMs) {
        this.delayMs = delayMs;
        return this;
    }

    /** 按调用序列设置延迟；越界后重复最后一条。 */
    public StubLlmServer delaySequence(long... delays) {
        this.delaySequence = delays == null ? new long[0] : delays.clone();
        return this;
    }

    /** 按调用方类型设置延迟，用于让索引与生成同时在途且各自停留可观测窗口。 */
    public StubLlmServer delayByKind(AgentKind kind, long ms) {
        Map<AgentKind, Long> copy = new EnumMap<>(AgentKind.class);
        copy.putAll(kindDelays);
        copy.put(kind, Math.max(0, ms));
        this.kindDelays = Map.copyOf(copy);
        return this;
    }

    public StubLlmServer clearKindDelays() {
        this.kindDelays = Map.of();
        return this;
    }

    public StubLlmServer usage(int prompt, int cacheHit, int completion) {
        promptTokens.set(prompt);
        cacheHitTokens.set(cacheHit);
        completionTokens.set(completion);
        return this;
    }

    /** 按调用序列设置 usage；越界后重复最后一条。 */
    public StubLlmServer usageSequence(int[]... usage) {
        List<int[]> copy = new ArrayList<>();
        if (usage != null) {
            for (int[] item : usage) {
                copy.add(item == null ? new int[]{0, 0, 0} : item.clone());
            }
        }
        this.usageSequence = List.copyOf(copy);
        this.usageIndex.set(0);
        return this;
    }

    /**
     * 每个请求在返回前等待屏障；parties 个请求同时在途才会一起放行。
     * 超时后放行并记一次 barrierTimeout，避免测试挂死。
     */
    public StubLlmServer barrier(int parties, long timeoutMs) {
        this.barrier = new CyclicBarrier(Math.max(1, parties));
        this.barrierTimeoutMs = timeoutMs;
        return this;
    }

    public StubLlmServer barrier(int parties) {
        return barrier(parties, 10_000);
    }

    public int maxConcurrent() {
        return maxConcurrent.get();
    }

    /** 当前仍在处理的请求数；软超时用例用它证明批/章调用确实在途。 */
    public int inFlight() {
        return inFlight.get();
    }

    public int barrierTimeouts() {
        return barrierTimeouts.get();
    }

    private void handle(HttpExchange exchange) throws IOException {
        int seq = callSeq.getAndIncrement();
        calls.incrementAndGet();
        String request = "";
        try (InputStream in = exchange.getRequestBody()) {
            request = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            requestBodies.add(request);
        }
        AgentKind kind = classify(request);
        requests.add(new RecordedRequest(seq, kind, request));

        int current = inFlight.incrementAndGet();
        maxConcurrent.accumulateAndGet(current, Math::max);
        try {
            awaitBarrier();
            long delay = delayFor(seq) + kindDelay(kind);
            if (delay > 0) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            Mode currentMode = mode;
            if (currentMode == Mode.RATE_LIMIT) {
                respond(exchange, 429, "{\"error\":{\"message\":\"rate limited\"}}");
                return;
            }
            if (currentMode == Mode.SERVER_ERROR) {
                respond(exchange, 500, "{\"error\":{\"message\":\"server error\"}}");
                return;
            }
            if (currentMode == Mode.INVALID_JSON) {
                respond(exchange, 200, "not-a-json");
                return;
            }
            String reply = replyFor(seq, kind, request);
            int[] usage = usageFor(seq);
            String body = "{\"id\":\"stub\",\"model\":\"stub-model\",\"choices\":[{\"index\":0,\"message\":"
                    + "{\"role\":\"assistant\",\"content\":" + quote(reply) + "},\"finish_reason\":\"stop\"}],"
                    + "\"usage\":{\"prompt_tokens\":" + usage[0]
                    + ",\"prompt_cache_hit_tokens\":" + usage[1]
                    + ",\"completion_tokens\":" + usage[2] + "}}";
            respond(exchange, 200, body);
        } finally {
            inFlight.decrementAndGet();
        }
    }

    private void awaitBarrier() {
        CyclicBarrier current = barrier;
        if (current == null) {
            return;
        }
        try {
            current.await(barrierTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            barrierTimeouts.incrementAndGet();
        } catch (BrokenBarrierException e) {
            // 另一请求超时或中断后放行，避免级联等待
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private long delayFor(int seq) {
        long[] sequence = delaySequence;
        if (sequence.length == 0) {
            return delayMs;
        }
        return sequence[Math.min(seq, sequence.length - 1)];
    }

    private long kindDelay(AgentKind kind) {
        return kindDelays.getOrDefault(kind, 0L);
    }

    private int[] usageFor(int seq) {
        List<int[]> sequence = usageSequence;
        if (sequence.isEmpty()) {
            return new int[]{promptTokens.get(), cacheHitTokens.get(), completionTokens.get()};
        }
        int index = Math.min(usageIndex.getAndIncrement(), sequence.size() - 1);
        return sequence.get(index);
    }

    private String replyFor(int seq, AgentKind kind, String request) {
        if (!contentSequence.isEmpty()) {
            return contentSequence.get(Math.min(sequenceIndex.getAndIncrement(),
                    contentSequence.size() - 1));
        }
        if (contentExplicit || !requestAware) {
            return content;
        }
        return switch (kind) {
            case INDEXER -> indexerReply(userContent(request));
            case WRITER -> writerReply(userContent(request));
            case REVIEWER -> "{\"findings\":[]}";
            default -> content;
        };
    }

    private static String indexerReply(String user) {
        Set<String> chunkIds = new LinkedHashSet<>();
        Matcher matcher = CHUNK_ID.matcher(user == null ? "" : user);
        while (matcher.find()) {
            chunkIds.add(matcher.group(1));
        }
        StringBuilder sb = new StringBuilder("{\"items\":[");
        boolean first = true;
        for (String chunkId : chunkIds) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append("{\"chunkId\":").append(quote(chunkId))
                    .append(",\"summary\":").append(quote("桩摘要：该片段测试内容"))
                    .append(",\"knowledgePoints\":[\"知识点A\",\"知识点B\"]")
                    .append(",\"priority\":\"常考\"}");
        }
        return sb.append("]}").toString();
    }

    private static String writerReply(String user) {
        Set<String> numbers = new LinkedHashSet<>();
        Matcher matcher = SLOT_ID.matcher(user == null ? "" : user);
        while (matcher.find()) {
            numbers.add(matcher.group(1));
        }
        if (numbers.isEmpty()) {
            numbers.add("1");
        }
        String firstSlot = "S" + numbers.iterator().next();
        String html = "<h2>测试章节</h2><p><span class=\"badge must\">必会</span>"
                + "桩生成知识点 [" + firstSlot + "]。</p>";
        StringBuilder citations = new StringBuilder("[");
        boolean first = true;
        for (String number : numbers) {
            if (!first) {
                citations.append(',');
            }
            first = false;
            citations.append(quote("S" + number));
        }
        citations.append(']');
        return "{\"html\":" + quote(html) + ",\"memory\":\"测试记忆\","
                + "\"citations\":" + citations + "}";
    }

    private static AgentKind classify(String request) {
        String system = systemContent(request);
        if (system.contains("课程资料索引助手")) {
            return AgentKind.INDEXER;
        }
        if (system.contains("复习指南") && system.contains("编写助手")) {
            return AgentKind.WRITER;
        }
        if (system.contains("质检员")) {
            return AgentKind.REVIEWER;
        }
        return AgentKind.OTHER;
    }

    private static String systemContent(String request) {
        try {
            JsonNode root = Json.MAPPER.readTree(request);
            for (JsonNode message : root.path("messages")) {
                if ("system".equals(message.path("role").asText())) {
                    return message.path("content").asText("");
                }
            }
        } catch (Exception ignored) {
            // 非法请求体按 OTHER 处理
        }
        return "";
    }

    private static String userContent(String request) {
        try {
            JsonNode root = Json.MAPPER.readTree(request);
            for (JsonNode message : root.path("messages")) {
                if ("user".equals(message.path("role").asText())) {
                    return message.path("content").asText("");
                }
            }
        } catch (Exception ignored) {
            // 非法请求体按空内容处理
        }
        return "";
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
        executor.shutdownNow();
    }
}