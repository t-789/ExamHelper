package com.examhelper.write;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Markdown + 原生 LaTeX 转标准复习指南 HTML：
 * 1. 先提取保护 $$...$$、\[...\]、\(...\)、$...$ 公式，避免 Markdown 解析破坏下标与反斜杠；
 * 2. 渲染标题、列表、表格、代码块、加粗/斜体与 [必会]/[常考]/[了解]/[查表定位] 徽章；
 * 3. 原样还原 LaTeX 公式（仅对公式内 HTML 尖括号做实体转义），供 MathJax 直接排版。
 * 若输入已是 HTML 结构则原样透传，兼容历史输出与测试桩。
 */
public final class MarkdownMathRenderer {

    private static final Pattern BLOCK_HTML = Pattern.compile(
            "(?is)<(?:h[1-6]|article|section|div|ul|ol|table|p)(?:\\s+[^>]*)?>");
    private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+(.+)$");
    private static final Pattern UNORDERED = Pattern.compile("^\\s*[-*+]\\s+(.+)$");
    private static final Pattern ORDERED = Pattern.compile("^\\s*\\d+[.)]\\s+(.+)$");
    private static final Pattern HR = Pattern.compile("^\\s*(?:---+|\\*\\*\\*+|___+)\\s*$");
    private static final Pattern ALLOWED_INLINE_HTML = Pattern.compile(
            "(?is)<span\\s+class\\s*=\\s*\"badge\\s+(?:must|often|know|lookup)\"\\s*>[^<]*</span>"
                    + "|<span\\s+class\\s*=\\s*'badge\\s+(?:must|often|know|lookup)'\\s*>[^<]*</span>"
                    + "|<br\\s*/?>");
    private static final Pattern INLINE_CODE = Pattern.compile("`([^`\n]+)`");
    private static final Pattern BOLD = Pattern.compile("\\*\\*(.+?)\\*\\*");
    private static final Pattern ITALIC = Pattern.compile("(?<!\\*)\\*([^*\\n]+?)\\*(?!\\*)");
    private static final Pattern PLACEHOLDER_TOKEN = Pattern.compile("EXAMMATHPH(\\d+)END");

    private MarkdownMathRenderer() {
    }

    public static boolean looksLikeHtml(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        return BLOCK_HTML.matcher(text).find();
    }

    /** 剥离数学公式内容，避免含 }} 等 LaTeX 花括号误触发模板占位符检查。 */
    public static String stripMath(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        List<String> ignored = new ArrayList<>();
        return extractMath(text, ignored, true);
    }

    public static String toHtml(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n').strip();
        if (looksLikeHtml(normalized)) {
            return normalized;
        }
        List<String> mathBlocks = new ArrayList<>();
        String protectedText = extractMath(normalized, mathBlocks, false);
        String rendered = renderMarkdown(protectedText);
        return restoreMath(rendered, mathBlocks);
    }

    private static String extractMath(String input, List<String> storage, boolean stripOnly) {
        StringBuilder out = new StringBuilder(input.length());
        int n = input.length();
        int i = 0;
        boolean atLineStart = true;
        while (i < n) {
            char c = input.charAt(i);
            // 跳过围栏代码块 ```...```
            if (atLineStart && input.startsWith("```", i)) {
                int end = input.indexOf("\n```", i + 3);
                if (end < 0) {
                    out.append(input, i, n);
                    break;
                }
                int afterFence = input.indexOf('\n', end + 4);
                int copyEnd = afterFence < 0 ? n : afterFence + 1;
                out.append(input, i, copyEnd);
                i = copyEnd;
                atLineStart = true;
                continue;
            }
            // 跳过行内代码 `...`
            if (c == '`') {
                int end = findInlineCodeEnd(input, i);
                if (end > i) {
                    out.append(input, i, end + 1);
                    atLineStart = false;
                    i = end + 1;
                    continue;
                }
            }
            // 1) $$...$$
            if (c == '$' && i + 1 < n && input.charAt(i + 1) == '$' && !isEscaped(input, i)) {
                int end = findClosingDoubleDollar(input, i + 2);
                if (end > i + 1) {
                    String math = input.substring(i, end + 2);
                    emitMath(out, storage, math, stripOnly);
                    atLineStart = false;
                    i = end + 2;
                    continue;
                }
            }
            // 2) \[...\] or \(...\)
            if (c == '\\' && i + 1 < n && !isEscaped(input, i)) {
                char next = input.charAt(i + 1);
                if (next == '[' || next == '(') {
                    char closeBracket = next == '[' ? ']' : ')';
                    int end = findClosingBackslashDelim(input, i + 2, closeBracket);
                    if (end > i + 1) {
                        String math = input.substring(i, end + 2);
                        emitMath(out, storage, math, stripOnly);
                        atLineStart = false;
                        i = end + 2;
                        continue;
                    }
                }
            }
            // 3) $...$
            if (c == '$' && !isEscaped(input, i)
                    && (i + 1 >= n || input.charAt(i + 1) != '$')) {
                int end = findClosingSingleDollar(input, i + 1);
                if (end > i + 1) {
                    String math = input.substring(i, end + 1);
                    emitMath(out, storage, math, stripOnly);
                    atLineStart = false;
                    i = end + 1;
                    continue;
                }
            }
            out.append(c);
            atLineStart = (c == '\n');
            i++;
        }
        return out.toString();
    }

    private static void emitMath(StringBuilder out, List<String> storage, String math,
                                 boolean stripOnly) {
        if (stripOnly) {
            out.append(" ");
            return;
        }
        int idx = storage.size();
        storage.add(math);
        out.append("EXAMMATHPH").append(idx).append("END");
    }

    private static int findInlineCodeEnd(String s, int start) {
        int n = s.length();
        for (int i = start + 1; i < n; i++) {
            char c = s.charAt(i);
            if (c == '\n') {
                return -1;
            }
            if (c == '`') {
                return i;
            }
        }
        return -1;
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
        if (from >= n) {
            return -1;
        }
        for (int i = from; i < n; i++) {
            char c = s.charAt(i);
            if (c == '\n' && i + 1 < n && s.charAt(i + 1) == '\n') {
                return -1;
            }
            if (c == '$' && !isEscaped(s, i)) {
                if (i + 1 < n && s.charAt(i + 1) == '$') {
                    return -1;
                }
                if (i == from) {
                    return -1;
                }
                return i;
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

    private static String renderMarkdown(String md) {
        String[] lines = md.split("\n", -1);
        StringBuilder html = new StringBuilder();
        int i = 0;
        while (i < lines.length) {
            String line = lines[i];
            String trimmed = line.strip();
            if (trimmed.isEmpty()) {
                i++;
                continue;
            }
            // 围栏代码块
            if (trimmed.startsWith("```")) {
                i++;
                StringBuilder code = new StringBuilder();
                while (i < lines.length && !lines[i].strip().startsWith("```")) {
                    if (!code.isEmpty()) {
                        code.append('\n');
                    }
                    code.append(lines[i]);
                    i++;
                }
                if (i < lines.length) {
                    i++;
                }
                html.append("<pre><code>").append(escHtml(code.toString()))
                        .append("</code></pre>\n");
                continue;
            }
            // 标题
            Matcher hm = HEADING.matcher(trimmed);
            if (hm.matches()) {
                int level = hm.group(1).length();
                int tagLevel = level <= 2 ? 2 : Math.min(4, level);
                html.append("<h").append(tagLevel).append(">")
                        .append(renderInline(hm.group(2).strip()))
                        .append("</h").append(tagLevel).append(">\n");
                i++;
                continue;
            }
            // 分隔线
            if (HR.matcher(trimmed).matches()) {
                html.append("<hr/>\n");
                i++;
                continue;
            }
            // 表格（需要至少 2 行且第 2 行为分隔行）
            if (trimmed.contains("|") && i + 1 < lines.length
                    && isTableSeparator(lines[i + 1])) {
                List<String> headers = splitTableRow(trimmed);
                i += 2;
                html.append("<table><thead><tr>");
                for (String h : headers) {
                    html.append("<th>").append(renderInline(h)).append("</th>");
                }
                html.append("</tr></thead><tbody>");
                while (i < lines.length) {
                    String rowLine = lines[i].strip();
                    if (rowLine.isEmpty() || !rowLine.contains("|")) {
                        break;
                    }
                    List<String> cells = splitTableRow(rowLine);
                    html.append("<tr>");
                    for (int c = 0; c < headers.size(); c++) {
                        String cell = c < cells.size() ? cells.get(c) : "";
                        html.append("<td>").append(renderInline(cell)).append("</td>");
                    }
                    html.append("</tr>");
                    i++;
                }
                html.append("</tbody></table>\n");
                continue;
            }
            // 引用块
            if (trimmed.startsWith(">")) {
                StringBuilder quote = new StringBuilder();
                while (i < lines.length && lines[i].strip().startsWith(">")) {
                    String q = lines[i].strip().substring(1).stripLeading();
                    if (!quote.isEmpty()) {
                        quote.append("<br/>");
                    }
                    quote.append(renderInline(q));
                    i++;
                }
                html.append("<blockquote><p>").append(quote).append("</p></blockquote>\n");
                continue;
            }
            // 无序列表
            if (UNORDERED.matcher(line).matches()) {
                html.append("<ul>");
                while (i < lines.length && UNORDERED.matcher(lines[i]).matches()) {
                    Matcher lm = UNORDERED.matcher(lines[i]);
                    lm.matches();
                    html.append("<li>").append(renderInline(lm.group(1).strip())).append("</li>");
                    i++;
                }
                html.append("</ul>\n");
                continue;
            }
            // 有序列表
            if (ORDERED.matcher(line).matches()) {
                html.append("<ol>");
                while (i < lines.length && ORDERED.matcher(lines[i]).matches()) {
                    Matcher lm = ORDERED.matcher(lines[i]);
                    lm.matches();
                    html.append("<li>").append(renderInline(lm.group(1).strip())).append("</li>");
                    i++;
                }
                html.append("</ol>\n");
                continue;
            }
            // 独立块级公式行（仅含占位符）
            if (isStandaloneMathLine(trimmed)) {
                html.append("<p>").append(trimmed).append("</p>\n");
                i++;
                continue;
            }
            // 普通段落
            StringBuilder para = new StringBuilder();
            while (i < lines.length) {
                String cur = lines[i];
                String curTrimmed = cur.strip();
                if (curTrimmed.isEmpty() || curTrimmed.startsWith("```")
                        || HEADING.matcher(curTrimmed).matches()
                        || HR.matcher(curTrimmed).matches()
                        || curTrimmed.startsWith(">")
                        || UNORDERED.matcher(cur).matches()
                        || ORDERED.matcher(cur).matches()
                        || (curTrimmed.contains("|") && i + 1 < lines.length
                                && isTableSeparator(lines[i + 1]))) {
                    break;
                }
                if (!para.isEmpty()) {
                    para.append('\n');
                }
                para.append(curTrimmed);
                i++;
            }
            html.append("<p>").append(renderInline(para.toString())).append("</p>\n");
        }
        return html.toString().strip();
    }

    private static boolean isStandaloneMathLine(String trimmed) {
        return PLACEHOLDER_TOKEN.matcher(trimmed).matches();
    }

    private static boolean isTableSeparator(String line) {
        String s = line == null ? "" : line.strip();
        if (!s.contains("-")) {
            return false;
        }
        String stripped = s.replace("|", "").replace("-", "").replace(":", "").strip();
        return stripped.isEmpty();
    }

    private static List<String> splitTableRow(String line) {
        String s = line.strip();
        if (s.startsWith("|")) {
            s = s.substring(1);
        }
        if (s.endsWith("|")) {
            s = s.substring(0, s.length() - 1);
        }
        List<String> cells = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length() && s.charAt(i + 1) == '|') {
                cur.append('|');
                i++;
            } else if (c == '|') {
                cells.add(cur.toString().strip());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        cells.add(cur.toString().strip());
        return cells;
    }

    private static String renderInline(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        // 1. 提取行内代码并保护
        List<String> inlineCodes = new ArrayList<>();
        Matcher codeM = INLINE_CODE.matcher(text);
        StringBuilder afterCode = new StringBuilder();
        while (codeM.find()) {
            int idx = inlineCodes.size();
            inlineCodes.add("<code>" + escHtml(codeM.group(1)) + "</code>");
            codeM.appendReplacement(afterCode, "EXAMCODEPH" + idx + "END");
        }
        codeM.appendTail(afterCode);

        // 2. 提取允许的轻量内联 HTML 标签（badge / br）并转义其余字符
        List<String> safeTags = new ArrayList<>();
        Matcher tagM = ALLOWED_INLINE_HTML.matcher(afterCode.toString());
        StringBuilder escaped = new StringBuilder();
        int last = 0;
        while (tagM.find()) {
            escaped.append(escHtml(afterCode.substring(last, tagM.start())));
            int idx = safeTags.size();
            safeTags.add(tagM.group(0));
            escaped.append("EXAMTAGPH").append(idx).append("END");
            last = tagM.end();
        }
        escaped.append(escHtml(afterCode.substring(last)));

        String s = escaped.toString();
        // 3. 优先级标签（中/英双语，统一映射到 badge must|often|know|lookup，不影响 [S1]/[P1]）
        s = s.replace("[必会]", "<span class=\"badge must\">必会</span>")
                .replace("[常考]", "<span class=\"badge often\">常考</span>")
                .replace("[了解]", "<span class=\"badge know\">了解</span>")
                .replace("[查表定位]", "<span class=\"badge lookup\">查表定位</span>")
                .replace("[Core]", "<span class=\"badge must\">Core</span>")
                .replace("[High-Freq]", "<span class=\"badge often\">High-Freq</span>")
                .replace("[Context]", "<span class=\"badge know\">Context</span>")
                .replace("[Ref]", "<span class=\"badge lookup\">Ref</span>");

        // 4. 加粗与星号斜体（不使用下划线斜体，避免误伤数学/变量下划线）
        s = BOLD.matcher(s).replaceAll("<strong>$1</strong>");
        s = ITALIC.matcher(s).replaceAll("<em>$1</em>");
        s = s.replace("\n", "<br/>");

        for (int idx = 0; idx < safeTags.size(); idx++) {
            s = s.replace("EXAMTAGPH" + idx + "END", safeTags.get(idx));
        }
        for (int idx = 0; idx < inlineCodes.size(); idx++) {
            s = s.replace("EXAMCODEPH" + idx + "END", inlineCodes.get(idx));
        }
        return s;
    }

    private static String restoreMath(String html, List<String> mathBlocks) {
        if (mathBlocks.isEmpty()) {
            return html;
        }
        Matcher m = PLACEHOLDER_TOKEN.matcher(html);
        StringBuilder out = new StringBuilder(html.length() + 128);
        while (m.find()) {
            int idx = Integer.parseInt(m.group(1));
            String math = idx >= 0 && idx < mathBlocks.size() ? mathBlocks.get(idx) : m.group(0);
            m.appendReplacement(out, Matcher.quoteReplacement(escapeMathForHtml(math)));
        }
        m.appendTail(out);
        return out.toString();
    }

    /** 仅转义公式内尖括号，防止 P(X<x) 破坏 HTML 标签解析；MathJax 会读取 textContent 还原。 */
    private static String escapeMathForHtml(String math) {
        return math.replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String escHtml(String s) {
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }
}
