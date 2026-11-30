package com.examhelper.llm;

import com.examhelper.config.ExamHelperProperties;
import com.examhelper.model.Models.TraceRow;
import com.examhelper.store.Db;
import com.examhelper.util.Json;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * OpenAI 兼容接口客户端。直接读取原始 usage 字段，
 * 记录 prompt_tokens / prompt_cache_hit_tokens / completion_tokens 三个数。
 * 429/5xx 指数退避重试；4xx 不重试；每次调用记录章节、成败与错误码。
 */
@Service
public class LlmClient {

    private static final Logger log = LoggerFactory.getLogger(LlmClient.class);

    public record LlmResult(String content, String model, int promptTokens,
                            int cacheHitTokens, int completionTokens) {
    }

    private static final class HttpStatusException extends RuntimeException {
        private final int status;

        HttpStatusException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private final ExamHelperProperties props;
    private final Db db;
    private final HttpClient http;
    private final AtomicLong callSeq = new AtomicLong();

    public LlmClient(ExamHelperProperties props, Db db) {
        this.props = props;
        this.db = db;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .build();
    }

    public boolean available() {
        String mock = props.llm().mock();
        if ("true".equalsIgnoreCase(mock)) {
            return false;
        }
        return props.llm().apiKey() != null && !props.llm().apiKey().isBlank();
    }

    public LlmResult chat(String taskId, String agent, String tier, String system, String user,
                          boolean jsonMode) {
        return chat(null, taskId, agent, null, tier, system, user, jsonMode,
                0);
    }

    /** 不设置应用侧单次输出 token 上限；输出容量由模型服务决定。 */
    public LlmResult chat(String userId, String taskId, String agent, String chapter, String tier,
                          String system, String user, boolean jsonMode) {
        return chat(userId, taskId, agent, chapter, tier, system, user, jsonMode, 0);
    }

    /** tier: flash(便宜) / pro(强)；chapter 用于 trace 归属，可为 null。 */
    public LlmResult chat(String taskId, String agent, String chapter, String tier,
                          String system, String user, boolean jsonMode, int maxTokens) {
        return chat(null, taskId, agent, chapter, tier, system, user, jsonMode, maxTokens);
    }

    /**
     * userId 用于把本次消耗计入用户日额度；为空时只记 trace（离线/测试）。
     * trace 与用量快表在同一短事务内写入，HTTP 请求不在事务中。
     */
    public LlmResult chat(String userId, String taskId, String agent, String chapter, String tier,
                          String system, String user, boolean jsonMode, int maxTokens) {
        return chat(userId, null, taskId, agent, chapter, tier, system, user, jsonMode, maxTokens);
    }

    /**
     * indexRunId 仅用于索引 trace 关联；task_id（看板键）保持原口径。
     * maxTokens 为旧调用方兼容参数，已不再限制输出，不发送 max_tokens/max_completion_tokens。
     */
    public LlmResult chat(String userId, String indexRunId, String taskId, String agent,
                          String chapter, String tier, String system, String user,
                          boolean jsonMode, int maxTokens) {
        if (!available()) {
            throw new IllegalStateException("LLM 未配置 API Key，当前为离线模式");
        }
        String model = "pro".equals(tier) ? props.llm().modelPro() : props.llm().modelFlash();
        ObjectNode body = Json.MAPPER.createObjectNode();
        body.put("model", model);
        body.put("temperature", 0.3);
        body.put("stream", false);
        ArrayNode messages = body.putArray("messages");
        messages.addObject().put("role", "system").put("content", system);
        messages.addObject().put("role", "user").put("content", user);
        if (jsonMode) {
            body.putObject("response_format").put("type", "json_object");
        }
        applyThinking(body, agent);
        String requestId = Json.id();
        int maxRetries = Math.max(1, props.llm().maxRetries());
        Exception last = null;

        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            long start = System.currentTimeMillis();
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(trimSlash(props.llm().baseUrl()) + "/chat/completions"))
                        .timeout(Duration.ofSeconds(props.llm().timeoutSeconds()))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + props.llm().apiKey())
                        .POST(HttpRequest.BodyPublishers.ofString(Json.write(body)))
                        .build();
                HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
                long latency = System.currentTimeMillis() - start;
                if (resp.statusCode() == 429 || resp.statusCode() >= 500) {
                    throw new HttpStatusException(resp.statusCode(),
                            "LLM 服务返回 " + resp.statusCode() + ": " + abbreviate(resp.body()));
                }
                if (resp.statusCode() >= 400) {
                    trace(userId, indexRunId, taskId, agent, model, chapter, 0, 0, 0, latency, false,
                            "HTTP_" + resp.statusCode(), requestId);
                    String contextBody = resp.body() == null ? "" : resp.body();
                    if (contextBody.contains("context_length_exceeded")
                            || contextBody.contains("context length")) {
                        throw new ModelLimitException("MODEL_CONTEXT_EXCEEDED",
                                "模型上下文长度超限: " + abbreviate(contextBody));
                    }
                    throw new IllegalArgumentException("LLM 请求失败 " + resp.statusCode() + ": "
                            + abbreviate(contextBody));
                }
                JsonNode root = Json.MAPPER.readTree(resp.body());
                String content = root.path("choices").path(0).path("message").path("content").asText("");
                String finishReason = root.path("choices").path(0).path("finish_reason").asText("");
                JsonNode usage = root.path("usage");
                int prompt = usage.path("prompt_tokens").asInt(0);
                int completion = usage.path("completion_tokens").asInt(0);
                int cacheHit = usage.path("prompt_cache_hit_tokens").asInt(0);
                int reasoning = usage.path("completion_tokens_details").path("reasoning_tokens").asInt(0);
                if (reasoning == 0) {
                    reasoning = usage.path("reasoning_tokens").asInt(0);
                }
                trace(userId, indexRunId, taskId, agent, model, chapter, prompt, cacheHit, completion,
                        latency, true, null, requestId);
                log.info("LLM {}#{} model={} chapter={} prompt={} cacheHit={} completion={} reasoning={} contentChars={} finish={} {}ms",
                        agent, callSeq.incrementAndGet(), model, chapter, prompt, cacheHit,
                        completion, reasoning, content.length(),
                        finishReason.isEmpty() ? "unknown" : finishReason, latency);
                if ("length".equals(finishReason)) {
                    throw new ModelLimitException("MODEL_OUTPUT_LIMIT",
                            "模型服务截断输出（finish_reason=length）；应用未设置单次输出 token 上限");
                }
                if (content.isBlank()) {
                    throw new LlmUnavailableException("LLM 返回空 content");
                }
                return new LlmResult(content, model, prompt, cacheHit, completion);
            } catch (IllegalArgumentException | ModelLimitException e) {
                throw e;
            } catch (LlmUnavailableException e) {
                throw e;
            } catch (Exception e) {
                last = e;
                long latency = System.currentTimeMillis() - start;
                String code = errorCode(e);
                trace(userId, indexRunId, taskId, agent, model, chapter, 0, 0, 0, latency, false, code, requestId);
                log.warn("LLM 调用失败（第 {}/{} 次，{}）: {}", attempt, maxRetries, code, e.toString());
                if (attempt < maxRetries) {
                    sleep(backoffMillis(attempt));
                }
            }
        }
        throw new LlmUnavailableException("LLM 调用失败: "
                + (last == null ? "unknown" : last.getMessage()), last);
    }

    private void applyThinking(ObjectNode body, String agent) {
        String globalThinking = norm(props.llm() == null ? null : props.llm().thinking());
        String globalEffort = norm(props.llm() == null ? null : props.llm().reasoningEffort());
        if ("Reviewer".equals(agent) && props.review() != null) {
            String reviewThinking = norm(props.review().thinking());
            if (!reviewThinking.isEmpty() && !"auto".equals(reviewThinking)
                    && !"inherit".equals(reviewThinking)) {
                if ("omit".equals(reviewThinking)) {
                    return;
                }
                if (isDisabledValue(reviewThinking)) {
                    body.putObject("thinking").put("type", "disabled");
                    return;
                }
                if (isEffortLevel(reviewThinking)) {
                    body.putObject("thinking").put("type", "enabled");
                    body.put("reasoning_effort", reviewThinking);
                    return;
                }
                if ("enabled".equals(reviewThinking) || "true".equals(reviewThinking)) {
                    body.putObject("thinking").put("type", "enabled");
                    if (isEffortLevel(globalEffort)) {
                        body.put("reasoning_effort", globalEffort);
                    }
                    return;
                }
            }
        }
        if ("omit".equals(globalThinking)) {
            return;
        }
        if (isDisabledValue(globalThinking) || isDisabledValue(globalEffort)) {
            body.putObject("thinking").put("type", "disabled");
            return;
        }
        if (isEffortLevel(globalEffort)) {
            body.putObject("thinking").put("type", "enabled");
            body.put("reasoning_effort", globalEffort);
            return;
        }
        if ("enabled".equals(globalThinking) || "true".equals(globalThinking)) {
            body.putObject("thinking").put("type", "enabled");
        }
    }

    private static String norm(String s) {
        return s == null ? "" : s.strip().toLowerCase(java.util.Locale.ROOT);
    }

    private static boolean isDisabledValue(String s) {
        return "disabled".equals(s) || "off".equals(s) || "none".equals(s) || "false".equals(s);
    }

    private static boolean isEffortLevel(String s) {
        return "low".equals(s) || "medium".equals(s) || "high".equals(s) || "max".equals(s);
    }

    private void trace(String userId, String indexRunId, String taskId, String agent,
                       String model, String chapter,
                       int prompt, int cacheHit, int completion, long latency,
                       boolean success, String errorCode, String requestId) {
        try {
            db.inTransaction(() -> {
                db.insertTrace(new TraceRow(taskId, userId, agent, model, prompt, cacheHit,
                        completion, latency, chapter, success, errorCode, requestId), indexRunId);
                if (success && prompt + completion > 0) {
                    db.addUsage(userId, java.time.LocalDate.now().toString(),
                            prompt, cacheHit, completion, false);
                }
            });
        } catch (Exception e) {
            log.warn("写入 agent_trace/usage 失败: {}", e.toString());
        }
    }

    private static String errorCode(Exception e) {
        if (e instanceof HttpStatusException h) {
            return h.status == 429 ? "RATE_LIMIT" : "SERVER_ERROR";
        }
        if (e instanceof com.fasterxml.jackson.core.JsonProcessingException) {
            return "BAD_JSON";
        }
        if (e instanceof java.net.http.HttpTimeoutException) {
            return "TIMEOUT";
        }
        if (e instanceof java.io.IOException) {
            return "NETWORK";
        }
        return "UNKNOWN";
    }

    private static long backoffMillis(int attempt) {
        return Math.min(8000L, 500L * (1L << Math.min(4, attempt - 1)));
    }

    private static String trimSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static String abbreviate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 300 ? s.substring(0, 300) + "…" : s;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
