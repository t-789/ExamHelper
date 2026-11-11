package com.examhelper.llm;

import com.examhelper.util.Json;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 结构化输出字段级校验。只负责识别问题，修复提示由调用方追加一次。
 * 优先级标签只允许四类：必会 / 常考 / 了解 / 查表定位。
 */
public final class SchemaValidator {

    public static final Set<String> PRIORITIES = Set.of("必会", "常考", "了解", "查表定位");

    private SchemaValidator() {
    }

    public record Validation(boolean valid, List<String> errors) {
    }

    public static JsonNode parseObject(String content) {
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("模型输出为空");
        }
        int first = content.indexOf('{');
        int last = content.lastIndexOf('}');
        if (first < 0 || last <= first) {
            throw new IllegalArgumentException("模型输出不是 JSON 对象");
        }
        try {
            return Json.MAPPER.readTree(content.substring(first, last + 1));
        } catch (Exception e) {
            throw new IllegalArgumentException("模型 JSON 解析失败", e);
        }
    }

    /** 块索引：summary / knowledgePoints / priority 必填。 */
    public static Validation validateChunkIndex(JsonNode node) {
        List<String> errors = new ArrayList<>();
        if (node == null || !node.isObject()) {
            return new Validation(false, List.of("NOT_OBJECT"));
        }
        if (text(node, "summary").isBlank()) {
            errors.add("MISSING_SUMMARY");
        }
        if (text(node, "priority").isBlank()) {
            errors.add("MISSING_PRIORITY");
        } else if (!PRIORITIES.contains(text(node, "priority"))) {
            errors.add("INVALID_PRIORITY");
        }
        if (!node.has("knowledgePoints") || !node.path("knowledgePoints").isArray()) {
            errors.add("MISSING_KNOWLEDGE_POINTS");
        }
        return new Validation(errors.isEmpty(), errors);
    }

    /** Writer 章节：html 必填且非空，memory / citations 必须存在。 */
    public static Validation validateWriter(JsonNode node, boolean strict) {
        List<String> errors = new ArrayList<>();
        if (node == null || !node.isObject()) {
            return new Validation(false, List.of("NOT_OBJECT"));
        }
        if (text(node, "html").isBlank()) {
            errors.add("EMPTY_HTML");
        }
        if (!node.has("memory")) {
            errors.add("MISSING_MEMORY");
        }
        if (!node.has("citations") || !node.path("citations").isArray()) {
            errors.add("MISSING_CITATIONS");
        }
        if (strict) {
            for (var it = node.fieldNames(); it.hasNext(); ) {
                String name = it.next();
                if (!Set.of("html", "memory", "citations").contains(name)) {
                    errors.add("UNKNOWN_FIELD:" + name);
                }
            }
        }
        return new Validation(errors.isEmpty(), errors);
    }

    public static String repairPrompt(List<String> errors) {
        return "\n\n上一次输出未通过结构校验：" + String.join("、", errors)
                + "。请只修正这些问题，补全必填字段，优先级只能是「必会/常考/了解/查表定位」，"
                + "仍只输出一个 JSON 对象，不要添加解释。";
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? "" : value.asText("").strip();
    }
}