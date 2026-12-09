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
    private static final int DEFAULT_MAX_HTML_CHARS = 24000;
    private static final int MAX_TOTAL_EXCERPT_CHARS = 6000;

    private static final String SYSTEM = """
            你是复习资料的质检员。只做检查，不改写、不补充、不输出 HTML。
            输入是一章复习内容的 HTML，以及该章被引用材料的摘录（编号 S1..Sn）。
            请检查四类问题：
            - CITATION_NOT_SUPPORTED：引用内容不能支撑该结论，或结论与材料不一致
            - FORMULA_MISSING_CONDITION：公式缺少适用条件或前提
            - ANSWER_QUESTIONABLE：练习题或答案存在明显错误
            - STRUCTURE_WEAK：知识点结构缺失、逻辑断裂或章节应付了事（若正文末尾注明因长度限制仅传节选，切勿将此节选截断误判为内容不完整）
            只输出一个 JSON 对象：{"findings":[{"rule":"CITATION_NOT_SUPPORTED","slot":"S2","message":"不超过80字的中文说明"}]}
            slot 为涉及的槽位（没有则留空字符串）。没有问题时输出 {"findings":[]}。
            不要输出解释、Markdown 或代码块。
            """;

    private static final String SYSTEM_EN = """
            You are a quality reviewer for academic study guides. Only flag issues; do not rewrite, expand, or output HTML.
            Input is one chapter's HTML plus excerpts of its cited source slots (S1..Sn).
            Check five issue categories:
            - CITATION_NOT_SUPPORTED: the cited excerpt does not support the claim or contradicts it
            - FORMULA_MISSING_CONDITION: a formula or criterion lacks applicability conditions or assumptions
            - ANSWER_QUESTIONABLE: a practice prompt, discussion point, or answer contains a clear factual error
            - STRUCTURE_WEAK: missing topic structure, broken logic, or superficial filler (if the end notes truncation due to length limit, do NOT treat truncation as incomplete content)
            - LANGUAGE_MISMATCH: chapter headings or body prose are not written in English (e.g., untranslated Chinese paragraphs)
            Output ONLY one JSON object: {"findings":[{"rule":"CITATION_NOT_SUPPORTED","slot":"S2","message":"Concise English explanation under 120 chars"}]}
            Leave slot as empty string if none applies. Output {"findings":[]} if no issues are found.
            Do not output explanations, Markdown, or code fences.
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
        return review(userId, taskId, chapter, html, slotToChunk, chunkLookup, docLookup,
                contextChars, DEFAULT_MAX_HTML_CHARS, severeRules);
    }

    /**
     * @param slotToChunk 本章槽位到 chunkId 的映射
     * @param contextChars 每条被引材料送入的摘录长度
     * @param maxHtmlChars 送入复核的最大正文字符数
     * @param severeRules 需要升级为致命的 LLM 规则
     */
    public List<ReviewFinding> review(String userId, String taskId, String chapter, String html,
                                      Map<String, String> slotToChunk,
                                      Function<String, ChunkRow> chunkLookup,
                                      Function<String, DocumentRow> docLookup,
                                      int contextChars, int maxHtmlChars,
                                      Set<String> severeRules) {
        return review(userId, taskId, chapter, html, slotToChunk, chunkLookup, docLookup,
                contextChars, maxHtmlChars, severeRules, "zh");
    }

    public List<ReviewFinding> review(String userId, String taskId, String chapter, String html,
                                      Map<String, String> slotToChunk,
                                      Function<String, ChunkRow> chunkLookup,
                                      Function<String, DocumentRow> docLookup,
                                      int contextChars, int maxHtmlChars,
                                      Set<String> severeRules, String language) {
        boolean english = "en".equalsIgnoreCase(language);
        String system = english ? SYSTEM_EN : SYSTEM;
        String user = buildUser(chapter, html, slotToChunk, chunkLookup, docLookup,
                contextChars, maxHtmlChars, english);
        LlmClient.LlmResult result = llm.chat(userId, taskId, AGENT, chapter, "flash",
                system, user, true);
        return parse(result.content(), severeRules);
    }

    private String buildUser(String chapter, String html, Map<String, String> slotToChunk,
                             Function<String, ChunkRow> chunkLookup,
                             Function<String, DocumentRow> docLookup,
                             int contextChars, int maxHtmlChars, boolean english) {
        String body = html == null ? "" : html;
        int htmlLimit = maxHtmlChars > 0 ? maxHtmlChars : DEFAULT_MAX_HTML_CHARS;
        if (body.length() > htmlLimit) {
            body = body.substring(0, htmlLimit)
                    + (english
                    ? "\n\n(Note: Truncated to first " + htmlLimit
                    + " chars due to length limit; do not flag truncation as incomplete content)"
                    : "\n\n（注意：因长度限制，以上仅为本章前 " + htmlLimit
                    + " 字符节选，切勿将此截断误判为章节内容不完整）");
        }
        int limit = Math.max(80, contextChars);
        StringBuilder sb = new StringBuilder();
        sb.append(english ? "Chapter: " : "本章：").append(chapter)
                .append(english ? "\n\nChapter HTML:\n" : "\n\n本章正文 HTML：\n")
                .append(body).append("\n");
        sb.append(english ? "\nCited source excerpts (this chapter only):\n" : "\n被引用材料摘录（仅限本章）：\n");
        Set<String> rendered = new LinkedHashSet<>();
        int totalExcerptChars = 0;
        for (String slot : slotToChunk.keySet()) {
            if (!body.contains("[" + slot + "]")) {
                continue;
            }
            ChunkRow chunk = chunkLookup.apply(slotToChunk.get(slot));
            if (chunk == null || !rendered.add(slot)) {
                continue;
            }
            DocumentRow doc = docLookup.apply(chunk.documentId());
            String text = chunk.text() == null ? "" : chunk.text();
            String excerpt = text.length() > limit ? text.substring(0, limit) + "…" : text;
            String block = english
                    ? "\n[" + slot + "] " + (doc == null ? "Unknown File" : doc.relPath())
                    + " · " + PromptBuilder.locUnitEn(chunk.locKind()) + " " + chunk.locStart()
                    + "\n" + excerpt + "\n"
                    : "\n[" + slot + "] 《"
                    + (doc == null ? "未知文件" : doc.relPath())
                    + "》第 " + chunk.locStart() + " "
                    + PromptBuilder.locUnit(chunk.locKind()) + "\n"
                    + excerpt + "\n";
            if (totalExcerptChars > 0
                    && totalExcerptChars + block.length() > MAX_TOTAL_EXCERPT_CHARS) {
                sb.append(english
                        ? "\n(Remaining cited excerpts omitted due to length cap; review the primary excerpts above)\n"
                        : "\n（其余被引材料摘录因总长度限制省略，仅对以上主要被引片段核对）\n");
                break;
            }
            sb.append(block);
            totalExcerptChars += block.length();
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
