package com.examhelper.review;

import com.examhelper.llm.LlmClient;
import com.examhelper.llm.SchemaValidator;
import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.write.PromptBuilder;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.springframework.stereotype.Component;

/**
 * LLM 复核：只读本章正文与被引材料摘录，只标记问题、不改写内容。
 * 输出未知规则一律忽略；超时/非法 JSON 由调用方捕获并降级为 task_event。
 */
@Component
public class LlmReviewer {

    public static final String AGENT = "Reviewer";

    private static final Set<String> KNOWN_RULES = Set.of(
            "CITATION_NOT_SUPPORTED", "FORMULA_MISSING_CONDITION",
            "ANSWER_QUESTIONABLE", "STRUCTURE_WEAK");
    private static final int MAX_HTML_CHARS = 6000;
    private static final int MAX_OUTPUT_TOKENS = 4096;

    private static final String SYSTEM = """
            你是复习资料的质检员。只做检查，不改写、不补充、不输出 HTML。
            输入是一章复习内容的 HTML，以及该章被引用材料的摘录（编号 S1..Sn）。
            请检查四类问题：
            - CITATION_NOT_SUPPORTED：引用内容不能支撑该结论，或结论与材料不一致
            - FORMULA_MISSING_CONDITION：公式缺少适用条件或前提
            - ANSWER_QUESTIONABLE：练习题或答案存在明显错误
            - STRUCTURE_WEAK：知识点结构缺失、逻辑断裂或章节应付了事
            只输出一个 JSON 对象：{"findings":[{"rule":"CITATION_NOT_SUPPORTED","slot":"S2","message":"不超过80字的中文说明"}]}
            slot 为涉及的槽位（没有则留空字符串）。没有问题时输出 {"findings":[]}。
            不要输出解释、Markdown 或代码块。
            """;

    private final LlmClient llm;

    public LlmReviewer(LlmClient llm) {
        this.llm = llm;
    }

    public boolean available() {
        return llm.available();
    }

    /**
     * @param slotToChunk 本章槽位到 chunkId 的映射
     * @param contextChars 每条被引材料送入的摘录长度
     * @param severeRules 需要升级为致命的 LLM 规则
     */
    public List<ReviewFinding> review(String userId, String taskId, String chapter, String html,
                                      Map<String, String> slotToChunk,
                                      Function<String, ChunkRow> chunkLookup,
                                      Function<String, DocumentRow> docLookup,
                                      int contextChars, Set<String> severeRules) {
        String system = SYSTEM;
        String user = buildUser(chapter, html, slotToChunk, chunkLookup, docLookup, contextChars);
        LlmClient.LlmResult result = llm.chat(userId, taskId, AGENT, chapter, "flash",
                system, user, true, MAX_OUTPUT_TOKENS);
        return parse(result.content(), severeRules);
    }

    private String buildUser(String chapter, String html, Map<String, String> slotToChunk,
                             Function<String, ChunkRow> chunkLookup,
                             Function<String, DocumentRow> docLookup, int contextChars) {
        String body = html == null ? "" : html;
        if (body.length() > MAX_HTML_CHARS) {
            body = body.substring(0, MAX_HTML_CHARS) + "…";
        }
        int limit = Math.max(80, contextChars);
        StringBuilder sb = new StringBuilder();
        sb.append("本章：").append(chapter).append("\n\n本章正文 HTML：\n").append(body).append("\n");
        sb.append("\n被引用材料摘录（仅限本章）：\n");
        Set<String> rendered = new LinkedHashSet<>();
        for (String slot : slotToChunk.keySet()) {
            if (!body.contains("[" + slot + "]")) {
                continue;
            }
            ChunkRow chunk = chunkLookup.apply(slotToChunk.get(slot));
            if (chunk == null || !rendered.add(slot)) {
                continue;
            }
            DocumentRow doc = docLookup.apply(chunk.documentId());
            sb.append("\n[").append(slot).append("] 《")
                    .append(doc == null ? "未知文件" : doc.relPath())
                    .append("》第 ").append(chunk.locStart()).append(" ")
                    .append(PromptBuilder.locUnit(chunk.locKind())).append("\n");
            String text = chunk.text() == null ? "" : chunk.text();
            sb.append(text.length() > limit ? text.substring(0, limit) + "…" : text).append("\n");
        }
        return sb.toString();
    }

    private List<ReviewFinding> parse(String content, Set<String> severeRules) {
        JsonNode root = SchemaValidator.parseObject(content);
        JsonNode arr = root.path("findings");
        if (!arr.isArray()) {
            throw new IllegalArgumentException("复核输出缺少 findings 数组");
        }
        List<ReviewFinding> findings = new ArrayList<>();
        for (JsonNode node : arr) {
            String rule = node.path("rule").asText("").strip().toUpperCase(java.util.Locale.ROOT);
            if (!KNOWN_RULES.contains(rule)) {
                continue;
            }
            String message = node.path("message").asText("").strip();
            if (message.isEmpty()) {
                continue;
            }
            if (message.length() > 200) {
                message = message.substring(0, 200);
            }
            String slot = node.path("slot").asText("").strip();
            String severity = severeRules != null && severeRules.contains(rule)
                    ? ReviewFinding.FATAL : ReviewFinding.WARNING;
            findings.add(new ReviewFinding(rule, severity, slot.isEmpty() ? null : slot,
                    message, ReviewFinding.LLM));
        }
        return findings;
    }
}