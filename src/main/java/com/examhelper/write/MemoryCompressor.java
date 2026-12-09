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
    private static final Pattern BLOCK_TAG = Pattern.compile(
            "(?is)</?(?:p|li|tr|td|th|h[1-6]|div|article|section|blockquote|ul|ol|table|thead|tbody|hr)\\b[^>]*>|<br\\s*/?>");
    private static final Pattern TAG = Pattern.compile("(?s)<[^>]+>");
    private static final Pattern LEADING_NOISE = Pattern.compile("^[：:·•\\s]+");
    private static final Pattern PURE_TRAP_LABEL = Pattern.compile(
            "^(?:常见)?(?:易错点?|易错提示|易错辨析|注意事项?|陷阱)[：:]*$");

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

        Set<String> formulas = new LinkedHashSet<>();
        Set<String> traps = new LinkedHashSet<>();
        String plain = TAG.matcher(BLOCK_TAG.matcher(text).replaceAll("\n")).replaceAll("");
        for (String raw : plain.split("\n")) {
            String line = LEADING_NOISE.matcher(raw.replaceAll("\\s+", " ").strip())
                    .replaceFirst("").strip();
            if (line.isEmpty() || isMetaLine(line)) {
                continue;
            }
            if (formulas.size() < 6 && (line.contains("=") || line.contains("公式"))) {
                formulas.add(trim(line, 60));
            }
            String lower = line.toLowerCase(java.util.Locale.ROOT);
            if (traps.size() < 4 && !PURE_TRAP_LABEL.matcher(line).matches()
                    && (line.contains("易错") || line.contains("注意")
                    || line.contains("陷阱") || lower.contains("pitfall")
                    || lower.contains("misconception") || lower.contains("caution"))) {
                traps.add(trim(line, 60));
            }
        }
        List<String> carry = new ArrayList<>();
        if (memory != null && !memory.isBlank()) {
            carry.add(trim(memory.strip(), 120));
        }
        List<String> uniqueCitations = citations == null
                ? List.of() : new ArrayList<>(new LinkedHashSet<>(citations));
        return new SectionMemory(chapter, new ArrayList<>(concepts), new ArrayList<>(formulas),
                new ArrayList<>(traps), List.of(), carry, uniqueCitations);
    }

    private static boolean isMetaLine(String line) {
        return line.contains("材料边界说明")
                || line.contains("本次没有提供")
                || line.contains("本次材料未覆盖")
                || line.contains("全课定位");
    }

    /** 渲染为紧凑文本，供下一章提示词使用；总长受 maxChars 限制。 */
    public static String render(List<SectionMemory> memories, int maxChars) {
        return render(memories, maxChars, false);
    }

    /** 双语渲染跨章记忆；english=true 时全部使用英文结构标签，减少英文生成时的中文语境污染。 */
    public static String render(List<SectionMemory> memories, int maxChars, boolean english) {
        StringBuilder sb = new StringBuilder();
        for (int i = memories.size() - 1; i >= 0; i--) {
            SectionMemory m = memories.get(i);
            StringBuilder block = new StringBuilder();
            block.append("- ").append(m.chapter()).append(english ? ": " : "：");
            if (!m.concepts().isEmpty()) {
                block.append(english ? "Concepts=" : "概念=")
                        .append(String.join(english ? ", " : "、", limit(m.concepts(), 5)))
                        .append(english ? "; " : "；");
            }
            if (!m.formulas().isEmpty()) {
                block.append(english ? "Formulas=" : "公式=")
                        .append(String.join(english ? "; " : "；", limit(m.formulas(), 3)))
                        .append(english ? "; " : "；");
            }
            if (!m.traps().isEmpty()) {
                block.append(english ? "Pitfalls=" : "易错=")
                        .append(String.join(english ? "; " : "；", limit(m.traps(), 2)))
                        .append(english ? "; " : "；");
            }
            if (!m.carryForward().isEmpty()) {
                block.append(english ? "Carry-forward=" : "衔接=")
                        .append(String.join(english ? "; " : "；", limit(m.carryForward(), 1)));
            }
            block.append("\n");
            if (sb.length() + block.length() > maxChars) {
                sb.insert(0, english ? "(Earlier chapter memories compressed)\n" : "（更早章节记忆已压缩）\n");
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