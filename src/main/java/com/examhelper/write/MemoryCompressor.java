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
    private static final Pattern TRAILING_JOINERS = Pattern.compile("[\\s，,；;：:]+$");
    private static final Pattern HTML_ENTITY = Pattern.compile("&(lt|gt|quot|#39|apos|nbsp|amp);");
    private static final Pattern LATEX_CMD = Pattern.compile("\\\\[a-zA-Z]+");
    private static final Pattern BARE_LATEX = Pattern.compile(
            "\\\\(?:sum|int|frac|le|leq|ge|geq|neq|approx|sim|infty|cdot|times|pm|sqrt|bar|hat|vec|mathbf|mathrm|text|quad|qquad|cup|cap|varnothing|partial|nabla|to|rightarrow|Rightarrow|alpha|beta|gamma|delta|theta|lambda|mu|pi|sigma|omega|Delta|Sigma|Omega|left|right|binom|ldots|cdots)(?![A-Za-z])|\\\\[,;!]");
    private static final Pattern PURE_TRAP_LABEL = Pattern.compile(
            "^(?:常见)?(?:易错点?|易错提示|易错辨析|注意事项?|陷阱)[：:]*$");

    private record MathSpan(int start, int end) {
    }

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
        String text = collapseNewlinesInMath(html == null ? "" : html);
        Set<String> concepts = new LinkedHashSet<>();
        Matcher h3 = H3.matcher(text);
        while (h3.find() && concepts.size() < 8) {
            String title = decodeHtmlEntities(TAG.matcher(h3.group(1)).replaceAll("")).strip();
            if (!title.isBlank()) {
                concepts.add(title);
            }
        }
        if (concepts.isEmpty() && memory != null && !memory.isBlank()) {
            concepts.add(trimMathSafe(memory.strip(), 40, 140));
        }

        Set<String> formulas = new LinkedHashSet<>();
        Set<String> traps = new LinkedHashSet<>();
        String plain = decodeHtmlEntities(htmlToPlainPreservingMath(text));
        for (String raw : plain.split("\n")) {
            String line = LEADING_NOISE.matcher(raw.replaceAll("\\s+", " ").strip())
                    .replaceFirst("").strip();
            if (line.isEmpty() || isMetaLine(line)) {
                continue;
            }
            if (formulas.size() < 6 && (line.contains("=")
                    || (line.contains("公式") && line.length() > 6)
                    || line.contains("\\[") || line.contains("$$"))) {
                formulas.add(trimMathSafe(line, 90, 360));
            }
            String lower = line.toLowerCase(java.util.Locale.ROOT);
            if (traps.size() < 4 && !PURE_TRAP_LABEL.matcher(line).matches()
                    && (line.contains("易错") || line.contains("注意")
                    || line.contains("陷阱") || lower.contains("pitfall")
                    || lower.contains("misconception") || lower.contains("caution"))) {
                traps.add(trimMathSafe(line, 80, 280));
            }
        }
        List<String> carry = new ArrayList<>();
        if (memory != null && !memory.isBlank()) {
            carry.add(trimMathSafe(memory.strip(), 140, 420));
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

    /** 剥离 HTML 标签时跳过公式定界符内部，防止 \(r<R\) 或 \(q_1q_2<0\) 中的小于号被误当成 HTML 标签吞掉。 */
    static String htmlToPlainPreservingMath(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        List<MathSpan> spans = findMathSpans(input, false);
        if (spans.isEmpty()) {
            return TAG.matcher(BLOCK_TAG.matcher(input).replaceAll("\n")).replaceAll("");
        }
        StringBuilder out = new StringBuilder(input.length());
        int cursor = 0;
        for (MathSpan span : spans) {
            if (span.start() > cursor) {
                String outside = input.substring(cursor, span.start());
                out.append(TAG.matcher(BLOCK_TAG.matcher(outside).replaceAll("\n")).replaceAll(""));
            }
            out.append(input, span.start(), span.end());
            cursor = span.end();
        }
        if (cursor < input.length()) {
            String tail = input.substring(cursor);
            out.append(TAG.matcher(BLOCK_TAG.matcher(tail).replaceAll("\n")).replaceAll(""));
        }
        return out.toString();
    }

    /** 将多行公式块内部换行压成空格，防止按行切分时丢失 \[...\] / $$...$$ 定界符。 */
    static String collapseNewlinesInMath(String input) {
        if (input == null || input.isEmpty() || (input.indexOf('\n') < 0 && input.indexOf('\r') < 0)) {
            return input == null ? "" : input;
        }
        List<MathSpan> spans = findMathSpans(input, false);
        if (spans.isEmpty()) {
            return input;
        }
        StringBuilder out = new StringBuilder(input.length());
        int cursor = 0;
        for (MathSpan span : spans) {
            if (span.start() > cursor) {
                out.append(input, cursor, span.start());
            }
            String math = input.substring(span.start(), span.end())
                    .replaceAll("\\s*[\\r\\n]+\\s*", " ");
            out.append(math);
            cursor = span.end();
        }
        if (cursor < input.length()) {
            out.append(input, cursor, input.length());
        }
        return out.toString();
    }

    /** 单遍解码常见 HTML 实体，避免公式中的 < / > 以 &lt; / &gt; 残留导致 MathJax 报错。 */
    static String decodeHtmlEntities(String input) {
        if (input == null || input.indexOf('&') < 0) {
            return input == null ? "" : input;
        }
        Matcher m = HTML_ENTITY.matcher(input);
        StringBuilder sb = new StringBuilder(input.length());
        while (m.find()) {
            String replacement = switch (m.group(1)) {
                case "lt" -> "<";
                case "gt" -> ">";
                case "quot" -> "\"";
                case "#39", "apos" -> "'";
                case "nbsp" -> " ";
                case "amp" -> "&";
                default -> m.group(0);
            };
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /**
     * 对历史落库的受损跨章摘要（公式被旧 60 字截断腰斩、多行公式丢定界符、残留 HTML 实体）
     * 用同一章节的原始 HTML 零成本重建结构化字段，保留原 carryForward / gaps / citations。
     * 正常摘要原样返回。
     */
    public static String repairDisplayMemory(String chapter, String html, String rawMemory) {
        if (rawMemory == null || rawMemory.isBlank()) {
            return rawMemory == null ? "" : rawMemory;
        }
        String trimmed = rawMemory.strip();
        if (html == null || html.isBlank() || !trimmed.startsWith("{")) {
            return rawMemory;
        }
        SectionMemory old;
        try {
            old = Json.read(trimmed, SectionMemory.class);
        } catch (Exception e) {
            return rawMemory;
        }
        if (old == null || !needsMathRepair(old)) {
            return rawMemory;
        }
        SectionMemory fresh = compress(chapter, html, null, old.citations());
        List<String> concepts = fresh.concepts().isEmpty()
                ? cleanStoredItems(old.concepts()) : fresh.concepts();
        List<String> formulas = fresh.formulas().isEmpty()
                ? cleanStoredItems(old.formulas()) : fresh.formulas();
        List<String> traps = fresh.traps().isEmpty() && old.traps() != null && !old.traps().isEmpty()
                ? cleanStoredItems(old.traps()) : fresh.traps();
        List<String> gaps = cleanStoredItems(old.gaps());
        List<String> carry = cleanStoredItems(old.carryForward());
        List<String> citations = old.citations() == null ? List.of() : old.citations();
        String effectiveChapter = old.chapter() != null && !old.chapter().isBlank() ? old.chapter() : chapter;
        return new SectionMemory(effectiveChapter, concepts, formulas, traps, gaps, carry, citations).toJson();
    }

    private static boolean needsMathRepair(SectionMemory memory) {
        return listNeedsRepair(memory.concepts(), false)
                || listNeedsRepair(memory.formulas(), true)
                || listNeedsRepair(memory.traps(), false)
                || listNeedsRepair(memory.gaps(), false)
                || listNeedsRepair(memory.carryForward(), false);
    }

    private static boolean listNeedsRepair(List<String> items, boolean checkBareLatex) {
        if (items == null) {
            return false;
        }
        for (String item : items) {
            if (item == null || item.isEmpty()) {
                continue;
            }
            if (HTML_ENTITY.matcher(item).find() || findUnclosedMathStart(item) >= 0) {
                return true;
            }
            if (checkBareLatex && !hasExplicitMathDelim(item) && BARE_LATEX.matcher(item).find()) {
                return true;
            }
        }
        return false;
    }

    private static List<String> cleanStoredItems(List<String> items) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>(items.size());
        for (String item : items) {
            if (item == null || item.isBlank()) {
                continue;
            }
            String decoded = decodeHtmlEntities(item.strip());
            out.add(stripUnclosedTrailingMath(decoded));
        }
        return out;
    }

    private static boolean hasExplicitMathDelim(String s) {
        return s.contains("\\(") || s.contains("\\[") || s.contains("$");
    }

    static String stripUnclosedTrailingMath(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        int openPos = findUnclosedMathStart(s);
        if (openPos <= 0) {
            return s;
        }
        String prefix = TRAILING_JOINERS.matcher(s.substring(0, openPos)).replaceFirst("");
        return prefix.isEmpty() ? s : prefix + "…";
    }

    /** 返回首个未闭合的 \(、\[ 或 $$ 起始位置；若全部配对闭合则返回 -1。 */
    static int findUnclosedMathStart(String s) {
        if (s == null || s.isEmpty()) {
            return -1;
        }
        int n = s.length();
        int i = 0;
        while (i < n) {
            char c = s.charAt(i);
            if (c == '$' && i + 1 < n && s.charAt(i + 1) == '$' && !isEscaped(s, i)) {
                int end = findClosingDoubleDollar(s, i + 2);
                if (end < 0) {
                    return i;
                }
                i = end + 2;
                continue;
            }
            if (c == '\\' && i + 1 < n && !isEscaped(s, i)) {
                char next = s.charAt(i + 1);
                if (next == '[' || next == '(') {
                    char closeBracket = next == '[' ? ']' : ')';
                    int end = findClosingBackslashDelim(s, i + 2, closeBracket);
                    if (end < 0) {
                        return i;
                    }
                    i = end + 2;
                    continue;
                }
            }
            i++;
        }
        return -1;
    }

    /** 按可见字数截断，将每个 LaTeX 公式视为不可分割的原子块，避免从公式中间腰斩。 */
    static String trimMathSafe(String s, int maxVisible) {
        return trimMathSafe(s, maxVisible, Math.max(maxVisible * 3, 240));
    }

    static String trimMathSafe(String s, int maxVisible, int rawHardCap) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        List<MathSpan> spans = findMathSpans(s, true);
        if (estimateVisibleLength(s, spans) <= maxVisible && s.length() <= rawHardCap) {
            return s;
        }
        int n = s.length();
        int i = 0;
        int vis = 0;
        int spanIdx = 0;
        boolean includedMath = false;
        int lastSentenceEnd = -1;
        int minSentenceVis = Math.max(20, maxVisible * 2 / 5);

        while (i < n) {
            if (spanIdx < spans.size() && i == spans.get(spanIdx).start()) {
                MathSpan span = spans.get(spanIdx);
                int spanVis = estimateMathSpanVisibleLength(s, span.start(), span.end());
                boolean fitsNormal = vis < maxVisible && span.end() <= rawHardCap;
                boolean keepFirstFormula = !includedMath && span.end() <= rawHardCap + 120;
                if (fitsNormal || keepFirstFormula) {
                    i = span.end();
                    vis += spanVis;
                    includedMath = true;
                    spanIdx++;
                    if (vis >= maxVisible || i >= rawHardCap) {
                        i = consumeTrailingCitationOrPunct(s, i);
                        return finishTrim(s, i, lastSentenceEnd);
                    }
                    continue;
                }
                String prefix = TRAILING_JOINERS.matcher(s.substring(0, span.start())).replaceFirst("");
                if (!prefix.isEmpty()) {
                    return prefix + "…";
                }
                // 公式本身超长且位于开头，尽量在 rawHardCap+120 内保留
                if (span.end() <= rawHardCap + 160) {
                    return span.end() < n ? s.substring(0, span.end()) + "…" : s;
                }
                break;
            }
            char c = s.charAt(i);
            i++;
            vis++;
            if (vis >= minSentenceVis && isSentenceTerminator(s, i - 1)) {
                lastSentenceEnd = i;
            }
            if (vis >= maxVisible || i >= rawHardCap) {
                return finishTrim(s, i, lastSentenceEnd);
            }
        }
        return finishTrim(s, Math.min(i, n), lastSentenceEnd);
    }

    private static int consumeTrailingCitationOrPunct(String s, int pos) {
        int n = s.length();
        int i = pos;
        while (i < n) {
            int j = i;
            while (j < n && s.charAt(j) == ' ') {
                j++;
            }
            if (j + 2 < n && s.charAt(j) == '[' && s.charAt(j + 1) == 'S') {
                int close = s.indexOf(']', j + 2);
                if (close > j + 2 && close - j <= 6) {
                    i = close + 1;
                    continue;
                }
            }
            break;
        }
        if (i < n && (s.charAt(i) == '。' || s.charAt(i) == '；' || s.charAt(i) == '.')) {
            i++;
        }
        return i;
    }

    private static boolean isSentenceTerminator(String s, int idx) {
        char c = s.charAt(idx);
        if (c == '。' || c == '；') {
            return true;
        }
        if (c == '.' || c == ';') {
            return idx + 1 >= s.length() || Character.isWhitespace(s.charAt(idx + 1));
        }
        return false;
    }

    private static String finishTrim(String s, int cut, int lastSentenceEnd) {
        int n = s.length();
        if (cut >= n) {
            return s;
        }
        if (lastSentenceEnd > 0 && cut - lastSentenceEnd <= 28) {
            return s.substring(0, lastSentenceEnd);
        }
        int safeCut = cut;
        // 避免把英文单词或 [S1] 引用槽位从中间切断
        if (safeCut > 12 && safeCut < n && isWordOrBracketChar(s.charAt(safeCut - 1))
                && isWordOrBracketChar(s.charAt(safeCut))) {
            int back = safeCut;
            while (back > safeCut - 16 && back > 0 && isWordOrBracketChar(s.charAt(back - 1))) {
                back--;
            }
            if (back > 0 && back > safeCut - 16) {
                safeCut = back;
            }
        }
        while (safeCut > 0 && s.charAt(safeCut - 1) == '\\') {
            safeCut--;
        }
        String head = TRAILING_JOINERS.matcher(s.substring(0, safeCut > 0 ? safeCut : cut)).replaceFirst("");
        if (head.isEmpty()) {
            head = s.substring(0, cut);
        }
        if (head.endsWith("。") || head.endsWith("；")) {
            return head;
        }
        return head + "…";
    }

    private static boolean isWordOrBracketChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9') || c == '[' || c == ']';
    }

    private static int estimateVisibleLength(String s, List<MathSpan> spans) {
        int total = 0;
        int cursor = 0;
        for (MathSpan span : spans) {
            total += Math.max(0, span.start() - cursor);
            total += estimateMathSpanVisibleLength(s, span.start(), span.end());
            cursor = span.end();
        }
        total += Math.max(0, s.length() - cursor);
        return total;
    }

    private static int estimateMathSpanVisibleLength(String s, int start, int end) {
        int innerStart = start;
        int innerEnd = end;
        if (end - start >= 4 && ((s.startsWith("\\(", start) && s.startsWith("\\)", end - 2))
                || (s.startsWith("\\[", start) && s.startsWith("\\]", end - 2))
                || (s.startsWith("$$", start) && s.startsWith("$$", end - 2)))) {
            innerStart += 2;
            innerEnd -= 2;
        } else if (end - start >= 2 && s.charAt(start) == '$' && s.charAt(end - 1) == '$') {
            innerStart += 1;
            innerEnd -= 1;
        }
        String inner = LATEX_CMD.matcher(s.substring(innerStart, innerEnd)).replaceAll("");
        int count = 0;
        for (int i = 0; i < inner.length(); i++) {
            char c = inner.charAt(i);
            if (c != '{' && c != '}' && c != '^' && c != '_' && c != '\\' && !Character.isWhitespace(c)) {
                count++;
            }
        }
        return Math.max(4, count);
    }

    private static List<MathSpan> findMathSpans(String s, boolean includeSingleDollar) {
        List<MathSpan> spans = new ArrayList<>();
        int n = s.length();
        int i = 0;
        while (i < n) {
            char c = s.charAt(i);
            if (c == '$' && i + 1 < n && s.charAt(i + 1) == '$' && !isEscaped(s, i)) {
                int end = findClosingDoubleDollar(s, i + 2);
                if (end > i + 1) {
                    spans.add(new MathSpan(i, end + 2));
                    i = end + 2;
                    continue;
                }
            } else if (c == '\\' && i + 1 < n && !isEscaped(s, i)) {
                char next = s.charAt(i + 1);
                if (next == '[' || next == '(') {
                    char closeBracket = next == '[' ? ']' : ')';
                    int end = findClosingBackslashDelim(s, i + 2, closeBracket);
                    if (end > i + 1) {
                        spans.add(new MathSpan(i, end + 2));
                        i = end + 2;
                        continue;
                    }
                }
            } else if (includeSingleDollar && c == '$' && !isEscaped(s, i)
                    && i + 1 < n && !Character.isWhitespace(s.charAt(i + 1)) && s.charAt(i + 1) != '$') {
                int end = findClosingSingleDollar(s, i + 1);
                if (end > i) {
                    spans.add(new MathSpan(i, end + 1));
                    i = end + 1;
                    continue;
                }
            }
            i++;
        }
        return spans;
    }

    private static int findClosingDoubleDollar(String s, int from) {
        int n = s.length();
        for (int i = from; i + 1 < n; i++) {
            if (s.charAt(i) == '$' && s.charAt(i + 1) == '$' && !isEscaped(s, i)) {
                return i;
            }
        }
        return -1;
    }

    private static int findClosingBackslashDelim(String s, int from, char closeBracket) {
        int n = s.length();
        for (int i = from; i + 1 < n; i++) {
            if (s.charAt(i) == '\\' && s.charAt(i + 1) == closeBracket && !isEscaped(s, i)) {
                return i;
            }
        }
        return -1;
    }

    private static int findClosingSingleDollar(String s, int from) {
        int n = s.length();
        for (int i = from; i < n; i++) {
            char c = s.charAt(i);
            if (c == '\n' || c == '\r') {
                return -1;
            }
            if (c == '$' && !isEscaped(s, i)) {
                if (i + 1 < n && s.charAt(i + 1) == '$') {
                    return -1;
                }
                if (i > from && !Character.isWhitespace(s.charAt(i - 1))) {
                    return i;
                }
                return -1;
            }
        }
        return -1;
    }

    private static boolean isEscaped(String s, int index) {
        int backslashes = 0;
        for (int i = index - 1; i >= 0 && s.charAt(i) == '\\'; i--) {
            backslashes++;
        }
        return (backslashes & 1) == 1;
    }
}