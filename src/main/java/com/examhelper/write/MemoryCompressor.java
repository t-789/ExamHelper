package com.examhelper.write;

import com.examhelper.util.Json;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 结构化跨章记忆：concepts / formulas / traps / gaps / carryForward / citations。
 * 配额压缩替代字符尾部截断，避免把公式适用条件切掉。
 */
public final class MemoryCompressor {

    private static final Pattern H3 = Pattern.compile("(?is)<h3[^>]*>(.*?)</h3>");
    private static final Pattern TAG = Pattern.compile("(?s)<[^>]+>");

    public record SectionMemory(
            String chapter,
            List<String> concepts,
            List<String> formulas,
            List<String> traps,
            List<String> gaps,
            List<String> carryForward,
            List<String> citations
    ) {
        public String toJson() {
            return Json.write(this);
        }
    }

    private MemoryCompressor() {
    }

    public static SectionMemory compress(String chapter, String html, String memory,
                                         List<String> citations) {
        String text = html == null ? "" : html;
        Set<String> concepts = new LinkedHashSet<>();
        Matcher h3 = H3.matcher(text);
        while (h3.find() && concepts.size() < 8) {
            String title = TAG.matcher(h3.group(1)).replaceAll("").strip();
            if (!title.isBlank()) {
                concepts.add(title);
            }
        }
        if (concepts.isEmpty() && memory != null && !memory.isBlank()) {
            concepts.add(memory.length() > 40 ? memory.substring(0, 40) : memory);
        }

        List<String> formulas = new ArrayList<>();
        List<String> traps = new ArrayList<>();
        for (String raw : TAG.matcher(text).replaceAll("\n").split("\n")) {
            String line = raw.strip();
            if (line.isEmpty()) {
                continue;
            }
            if (formulas.size() < 6 && (line.contains("=") || line.contains("公式"))) {
                formulas.add(trim(line, 60));
            }
            if (traps.size() < 4 && (line.contains("易错") || line.contains("注意")
                    || line.contains("陷阱"))) {
                traps.add(trim(line, 60));
            }
        }
        List<String> carry = new ArrayList<>();
        if (memory != null && !memory.isBlank()) {
            carry.add(trim(memory.strip(), 120));
        }
        return new SectionMemory(chapter, new ArrayList<>(concepts), formulas, traps,
                List.of(), carry, citations == null ? List.of() : new ArrayList<>(citations));
    }

    /** 渲染为紧凑文本，供下一章提示词使用；总长受 maxChars 限制。 */
    public static String render(List<SectionMemory> memories, int maxChars) {
        StringBuilder sb = new StringBuilder();
        for (int i = memories.size() - 1; i >= 0; i--) {
            SectionMemory m = memories.get(i);
            StringBuilder block = new StringBuilder();
            block.append("- ").append(m.chapter()).append("：");
            if (!m.concepts().isEmpty()) {
                block.append("概念=").append(String.join("、", limit(m.concepts(), 5))).append("；");
            }
            if (!m.formulas().isEmpty()) {
                block.append("公式=").append(String.join("；", limit(m.formulas(), 3))).append("；");
            }
            if (!m.traps().isEmpty()) {
                block.append("易错=").append(String.join("；", limit(m.traps(), 2))).append("；");
            }
            if (!m.carryForward().isEmpty()) {
                block.append("衔接=").append(String.join("；", limit(m.carryForward(), 1)));
            }
            block.append("\n");
            if (sb.length() + block.length() > maxChars) {
                sb.insert(0, "（更早章节记忆已压缩）\n");
                break;
            }
            sb.insert(0, block);
        }
        return sb.toString().strip();
    }

    private static List<String> limit(List<String> values, int max) {
        return values.size() <= max ? values : values.subList(0, max);
    }

    private static String trim(String s, int max) {
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }
}