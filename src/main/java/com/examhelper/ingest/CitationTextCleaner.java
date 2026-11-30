package com.examhelper.ingest;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 纯函数展示清洗器：面向历史已入库 chunk 与题库原文的保守格式化清洗，
 * 处理 U+FFFD、Wingdings/Symbol 列表符、2D 括号分段碎片、孤立图注行与中文硬折行。
 */
public final class CitationTextCleaner {

    public record Cleaned(String text, boolean hasFormulaGap) {
    }

    private static final String FORMULA_LINE_PLACEHOLDER = "[此处含公式/符号排版，详见原课件该页]";
    private static final String EMPTY_FALLBACK = "（本页以公式或图示为主，请直接对照原课件对应页码）";

    private static final Pattern ZERO_WIDTH = Pattern.compile("[\\u200B-\\u200D\\uFEFF]");
    private static final Pattern BRACKET_PIECE = Pattern.compile("[\\u239B-\\u23B3]");
    private static final Pattern EXPLICIT_BULLET = Pattern.compile(
            "^\\s*([➢◆▪▫•●○■□▶►])\\s+(?=\\S)");
    private static final Pattern LETTER_BULLET = Pattern.compile(
            "^\\s*([qlp])\\s+(?=[\\u4e00-\\u9fa5])");
    private static final Pattern ANY_LETTER_BULLET = Pattern.compile(
            "^\\s*([qlp])\\s+(?!(?:[=<>+\\-*/≈≤≥]|is\\b|are\\b|was\\b|of\\b|in\\b|to\\b|and\\b|or\\b))(?=\\S)");
    private static final Pattern CJK_WORD = Pattern.compile("[\\u4e00-\\u9fa5]{2,}");
    private static final Pattern ENG_WORD = Pattern.compile("[a-zA-Z]{3,}");
    private static final Pattern REPLACEMENT_RUN = Pattern.compile(
            "[\\s\\p{Punct}a-zA-Z0-9∅∙⋅±×÷=<>∈∉⊂⊃∪∩≤≥≈≠∞∑∏∫√\\u239B-\\u23B3\\uFFFD]*\\uFFFD"
                    + "[\\s\\p{Punct}a-zA-Z0-9∅∙⋅±×÷=<>∈∉⊂⊃∪∩≤≥≈≠∞∑∏∫√\\u239B-\\u23B3\\uFFFD]*");
    private static final Pattern ISOLATED_DIAGRAM_LABEL = Pattern.compile(
            "^['\"()\\[\\]]?[A-Za-z]{1,2}['\"()\\[\\],.;:]?$");
    private static final Pattern LEADING_LIST_OR_NUM = Pattern.compile(
            "^(?:•\\s|\\d+[.、)）]|[(（]\\d+[)）]|第[一二三四五六七八九十\\d]+[章节讲点条]|[一二三四五六七八九十]+、|#+\\s|[-*]\\s)");

    private CitationTextCleaner() {
    }

    public static Cleaned formatForDisplay(String rawText) {
        if (rawText == null || rawText.isBlank()) {
            return new Cleaned(EMPTY_FALLBACK, true);
        }
        String normalized = SymbolFontNormalizer.normalize(rawText)
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .replace('\u00A0', ' ');
        normalized = ZERO_WIDTH.matcher(normalized).replaceAll("");

        boolean hasFormulaGap = normalized.indexOf('\uFFFD') >= 0
                || BRACKET_PIECE.matcher(normalized).find();

        String[] rawLines = normalized.split("\n", -1);
        int letterBulletCount = 0;
        for (String line : rawLines) {
            if (ANY_LETTER_BULLET.matcher(line).find()) {
                letterBulletCount++;
            }
        }
        boolean multiLetterBullets = letterBulletCount >= 2;

        List<String> processed = new ArrayList<>(rawLines.length);
        boolean lastWasPlaceholder = false;
        for (String rawLine : rawLines) {
            String line = rawLine.replaceAll("[ \\t]+", " ").strip();
            if (line.isEmpty()) {
                if (!processed.isEmpty() && !processed.get(processed.size() - 1).isEmpty()) {
                    processed.add("");
                }
                continue;
            }
            line = normalizeLeadingBullet(line, multiLetterBullets);

            if (isGarbledOrFormulaFragmentLine(line)) {
                hasFormulaGap = true;
                if (!lastWasPlaceholder) {
                    if (!processed.isEmpty() && processed.get(processed.size() - 1).isEmpty()) {
                        // keep single separation if any, placeholder itself breaks continuity
                    }
                    processed.add(FORMULA_LINE_PLACEHOLDER);
                    lastWasPlaceholder = true;
                }
                continue;
            }

            if (isIsolatedDiagramLabel(line)) {
                continue;
            }

            if (line.indexOf('\uFFFD') >= 0 || BRACKET_PIECE.matcher(line).find()) {
                hasFormulaGap = true;
                line = cleanInlineFormulaGaps(line);
                if (line.isEmpty()) {
                    if (!lastWasPlaceholder) {
                        processed.add(FORMULA_LINE_PLACEHOLDER);
                        lastWasPlaceholder = true;
                    }
                    continue;
                }
            }

            lastWasPlaceholder = false;
            processed.add(line);
        }

        // Collapse trailing/leading blanks and consecutive blanks around placeholders
        List<String> compacted = new ArrayList<>(processed.size());
        for (String line : processed) {
            if (line.isEmpty()) {
                if (compacted.isEmpty() || compacted.get(compacted.size() - 1).isEmpty()) {
                    continue;
                }
                compacted.add("");
            } else {
                compacted.add(line);
            }
        }
        while (!compacted.isEmpty() && compacted.get(compacted.size() - 1).isEmpty()) {
            compacted.remove(compacted.size() - 1);
        }

        // 合并中文硬折行
        List<String> merged = new ArrayList<>(compacted.size());
        for (String line : compacted) {
            if (merged.isEmpty()) {
                merged.add(line);
                continue;
            }
            int lastIdx = merged.size() - 1;
            String prev = merged.get(lastIdx);
            if (shouldJoinChineseLines(prev, line)) {
                merged.set(lastIdx, prev + line);
            } else {
                merged.add(line);
            }
        }

        String result = String.join("\n", merged).strip();
        if (result.isEmpty()) {
            return new Cleaned(EMPTY_FALLBACK, true);
        }
        return new Cleaned(result, hasFormulaGap);
    }

    private static String normalizeLeadingBullet(String line, boolean multiLetterBullets) {
        Matcher explicit = EXPLICIT_BULLET.matcher(line);
        if (explicit.find()) {
            return "• " + line.substring(explicit.end());
        }
        Matcher cjkLetter = LETTER_BULLET.matcher(line);
        if (cjkLetter.find()) {
            return "• " + line.substring(cjkLetter.end());
        }
        if (multiLetterBullets) {
            Matcher anyLetter = ANY_LETTER_BULLET.matcher(line);
            if (anyLetter.find()) {
                return "• " + line.substring(anyLetter.end());
            }
        }
        return line;
    }

    private static boolean isGarbledOrFormulaFragmentLine(String line) {
        String compact = line.replaceAll("\\s+", "");
        if (compact.isEmpty()) {
            return false;
        }
        int fffdCount = 0;
        int bracketCount = 0;
        for (int i = 0; i < compact.length(); i++) {
            char ch = compact.charAt(i);
            if (ch == '\uFFFD') {
                fffdCount++;
            } else if (ch >= '\u239B' && ch <= '\u23B3') {
                bracketCount++;
            }
        }
        if (fffdCount == 0 && bracketCount == 0) {
            return false;
        }
        if (fffdCount * 4 >= compact.length()) {
            return true;
        }
        boolean hasReadableWord = CJK_WORD.matcher(line).find() || ENG_WORD.matcher(line).find();
        return !hasReadableWord;
    }

    private static String cleanInlineFormulaGaps(String line) {
        String out = BRACKET_PIECE.matcher(line).replaceAll(" ");
        out = REPLACEMENT_RUN.matcher(out).replaceAll(" [公式] ");
        out = out.replace('\uFFFD', ' ');
        out = out.replaceAll("[ \\t]{2,}", " ").strip();
        // Clean spaces next to Chinese punctuation introduced by placeholder replacement
        out = out.replaceAll(" ([，。；：！？、）])", "$1");
        out = out.replaceAll("([（]) ", "$1");
        return out.strip();
    }

    private static boolean isIsolatedDiagramLabel(String line) {
        if (line.length() > 4) {
            return false;
        }
        if (line.indexOf('=') >= 0) {
            return false;
        }
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (Character.isDigit(ch) || (ch >= '\u4e00' && ch <= '\u9fa5')) {
                return false;
            }
        }
        return ISOLATED_DIAGRAM_LABEL.matcher(line).matches();
    }

    private static boolean shouldJoinChineseLines(String prev, String next) {
        if (prev.isEmpty() || next.isEmpty()) {
            return false;
        }
        if (FORMULA_LINE_PLACEHOLDER.equals(prev) || FORMULA_LINE_PLACEHOLDER.equals(next)) {
            return false;
        }
        if (LEADING_LIST_OR_NUM.matcher(prev).find() || LEADING_LIST_OR_NUM.matcher(next).find()) {
            return false;
        }
        char prevLast = prev.charAt(prev.length() - 1);
        char nextFirst = next.charAt(0);
        boolean prevJoinable = isCjk(prevLast) || prevLast == '，' || prevLast == '、';
        return prevJoinable && isCjk(nextFirst);
    }

    private static boolean isCjk(char ch) {
        return ch >= '\u4e00' && ch <= '\u9fa5';
    }
}
