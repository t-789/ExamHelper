package com.examhelper.plan;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把自然语言需求解析为章节范围、深度与是否出题。
 * 无法识别时回退全部章节 + 默认深度，不抛异常。
 */
public final class ScopeParser {

    private static final Pattern RANGE = Pattern.compile(
            "第\\s*([一二三四五六七八九十两\\d]+)\\s*章?\\s*(?:到|至|-|~|—)\\s*第?\\s*([一二三四五六七八九十两\\d]+)\\s*章");
    private static final Pattern FIRST_N = Pattern.compile("前\\s*([一二三四五六七八九十两\\d]+)\\s*章");
    private static final Pattern CHAPTERS = Pattern.compile(
            "第\\s*([一二三四五六七八九十\\d、,，和及\\s]+?)\\s*章");
    private static final Pattern SINGLE = Pattern.compile("([一二三四五六七八九十两\\d]+)");
    private static final Pattern SIMPLE_RANGE = Pattern.compile(
            "(?<!第)\\s*(\\d{1,2}|[一二三四五六七八九])\\s*(?:到|至|-|~|—)\\s*(\\d{1,2}|[一二三四五六七八九])\\s*章");
    private static final Pattern COMPACT = Pattern.compile(
            "(?<![第\\d])([1-9一二三四五六七八九]{2,8})\\s*(?:章|[一二三四五六七八九]\\s*章)");

    private ScopeParser() {
    }

    public static PlanSpec parse(String request, int chapterCount, String defaultDepth) {
        String raw = request == null ? "" : request.strip();
        String depth = defaultDepth == null || defaultDepth.isBlank() ? "standard" : defaultDepth;
        if (raw.contains("详细") || raw.contains("深入") || raw.contains("吃透")) {
            depth = "deep";
        } else if (raw.contains("速通") || raw.contains("简要") || raw.contains("快速")) {
            depth = "brief";
        }
        boolean formulaOnly = raw.contains("只看公式") || raw.contains("公式表");
        boolean needPractice = !formulaOnly
                && (raw.contains("出题") || raw.contains("练习") || raw.contains("做题")
                || raw.contains("自测") || raw.contains("题目") || raw.contains("道题")
                || raw.matches(".*[出做]\\s*\\d*\\s*题.*"));

        if (raw.isBlank() || raw.contains("全部") || raw.contains("所有") || raw.contains("整门")) {
            return new PlanSpec(Set.of(), depth, needPractice, formulaOnly, raw);
        }

        Set<Integer> chapters = new LinkedHashSet<>();
        Matcher range = RANGE.matcher(raw);
        while (range.find()) {
            int from = number(range.group(1));
            int to = number(range.group(2));
            if (from > 0 && to >= from) {
                for (int i = from; i <= Math.min(to, Math.max(chapterCount, to)); i++) {
                    chapters.add(i);
                }
            }
        }
        Matcher first = FIRST_N.matcher(raw);
        while (first.find()) {
            int n = number(first.group(1));
            for (int i = 1; i <= n && i <= Math.max(chapterCount, n); i++) {
                chapters.add(i);
            }
        }
        Matcher multi = CHAPTERS.matcher(raw);
        while (multi.find()) {
            Matcher single = SINGLE.matcher(multi.group(1));
            while (single.find()) {
                int n = number(single.group(1));
                if (n > 0) {
                    chapters.add(n);
                }
            }
        }
        Matcher simpleRange = SIMPLE_RANGE.matcher(raw);
        while (simpleRange.find()) {
            int from = number(simpleRange.group(1));
            int to = number(simpleRange.group(2));
            if (from > 0 && to >= from) {
                for (int i = from; i <= to; i++) {
                    chapters.add(i);
                }
            }
        }
        Matcher compact = COMPACT.matcher(raw);
        while (compact.find()) {
            addCompact(compact.group(1), chapters);
        }
        if (chapters.isEmpty()) {
            return new PlanSpec(Set.of(), depth, needPractice, formulaOnly, raw);
        }
        return new PlanSpec(chapters, depth, needPractice, formulaOnly, raw);
    }

    /** 连写章节号逐位拆分：3456四章 / 三四五六章 → {3,4,5,6}。 */
    private static void addCompact(String digits, Set<Integer> chapters) {
        for (char c : digits.toCharArray()) {
            int n = "一二三四五六七八九".indexOf(c);
            if (n >= 0) {
                chapters.add(n + 1);
            } else if (c >= '1' && c <= '9') {
                chapters.add(c - '0');
            }
        }
    }

    static int number(String text) {
        String value = text == null ? "" : text.strip();
        if (value.isEmpty()) {
            return 0;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ignored) {
            // 中文数字
        }
        return chineseNumber(value);
    }

    private static int chineseNumber(String value) {
        int total = 0;
        int current = 0;
        for (char c : value.replace('两', '二').toCharArray()) {
            int digit = "零一二三四五六七八九".indexOf(c);
            if (digit >= 0) {
                current = digit;
            } else if (c == '十') {
                total += (current == 0 ? 1 : current) * 10;
                current = 0;
            } else if (c == '百') {
                total += (current == 0 ? 1 : current) * 100;
                current = 0;
            }
        }
        return total + current;
    }
}