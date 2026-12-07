package com.examhelper.practice;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

public final class ChapterNameMatcher {

    private static final Set<String> GENERIC = Set.of(
            "本章", "课程", "复习", "基础", "概述", "简介", "知识", "方法", "问题", "内容", "重点",
            "封面", "目录", "标题", "标题页", "课程封面", "章节封面", "章节目录", "课程目录",
            "课程简介", "章节标题", "章节结构", "课程信息",
            "定义", "概念", "原理", "性质", "公式", "应用", "例题", "习题", "总结", "小结",
            "思考", "讨论", "条件", "特点", "分类", "方向", "大小", "单位", "意义", "关系",
            "计算", "推导", "分析", "比较", "规律", "现象", "实验", "结论",
            "物理意义", "注意事项", "基本概念", "两类问题", "解题步骤", "常见题型", "授课教师",
            "初始条件", "坐标原点", "坐标系", "参考系",
            "cos", "sin", "tan", "cot", "sec", "csc", "log", "exp", "lim", "max", "min",
            "abs", "mod", "dim", "det", "arg", "sup", "inf", "deg", "rad");

    private static final Pattern CHAPTER_PREFIX = Pattern.compile(
            "(?i)^(?:第\\s*[0-9一二三四五六七八九十百两]+\\s*章|chap\\s*\\d+|chapter\\s*\\d+)");
    private static final Pattern PAREN_BLOCK = Pattern.compile("[（(].*?[）)]");
    private static final Pattern TITLE_SPLIT = Pattern.compile("[\\s，,、：:·\\-/（）()的]+");
    private static final Pattern TOPIC_SPLIT = Pattern.compile(
            "[\\s，,、：:；;。·\\-/（）()\\[\\]【】与和及的]+");
    private static final Pattern PUNCT_AND_SPACE = Pattern.compile(
            "[\\s，。；：、,.!?！？\\-_（）()\\[\\]【】《》\"'“”‘’]+");
    private static final Pattern GREEK_LETTER = Pattern.compile("[α-ωΑ-Ω]");
    private static final Pattern FORMULA_OP = Pattern.compile("[=<>+*/^]");
    private static final Pattern PURE_ASCII_ALNUM = Pattern.compile("[a-z0-9]+");
    private static final Pattern PURE_DIGITS = Pattern.compile("\\d+");

    public List<String> matchedTerms(String chapterName, String... texts) {
        String normalizedChapter = normalize(chapterName);
        if (normalizedChapter.length() < 2) {
            return List.of();
        }
        List<String> terms = new ArrayList<>();
        for (String term : candidates(chapterName)) {
            if (term.length() < 2 || GENERIC.contains(term)) {
                continue;
            }
            for (String text : texts) {
                if (normalize(text).contains(term)) {
                    terms.add(term);
                    break;
                }
            }
        }
        return List.copyOf(new LinkedHashSet<>(terms));
    }

    /** 校验归一化后的主题词是否具备检索区分度。 */
    public static boolean isValidTerm(String normalizedTerm) {
        if (normalizedTerm == null) {
            return false;
        }
        int len = normalizedTerm.length();
        if (len < 2 || len > 12 || GENERIC.contains(normalizedTerm)) {
            return false;
        }
        if (GREEK_LETTER.matcher(normalizedTerm).find()
                || FORMULA_OP.matcher(normalizedTerm).find()
                || PURE_DIGITS.matcher(normalizedTerm).matches()) {
            return false;
        }
        if (PURE_ASCII_ALNUM.matcher(normalizedTerm).matches()) {
            if (len < 3) {
                return false;
            }
            int letters = 0;
            for (int i = 0; i < len; i++) {
                char ch = normalizedTerm.charAt(i);
                if (ch >= 'a' && ch <= 'z') {
                    letters++;
                }
            }
            return letters >= 2;
        }
        return true;
    }

    /** 从章节标题提取核心主题词。 */
    public static Set<String> extractTitleTerms(String chapterName) {
        if (chapterName == null || chapterName.isBlank()) {
            return Set.of();
        }
        String stripped = PAREN_BLOCK.matcher(CHAPTER_PREFIX.matcher(chapterName.strip()).replaceFirst(""))
                .replaceAll("");
        Set<String> terms = new LinkedHashSet<>();
        for (String part : TITLE_SPLIT.split(stripped)) {
            String clean = normalize(part);
            if (isValidTerm(clean)) {
                terms.add(clean);
            }
        }
        return Set.copyOf(terms);
    }

    /**
     * 结合章节标题、已索引知识点（KnowledgeMap/chunk_index）提取本章核心关键词；
     * 若无已索引知识点，回退使用讲义片段标题与摘要。
     */
    public static Set<String> extractTopicTerms(String chapterName, Collection<String> knowledgePoints,
                                                Collection<String> fallbackTexts) {
        Set<String> terms = new LinkedHashSet<>(extractTitleTerms(chapterName));
        Collection<String> source = (knowledgePoints != null && !knowledgePoints.isEmpty())
                ? knowledgePoints : fallbackTexts;
        if (source != null) {
            for (String item : source) {
                if (item == null || item.isBlank()) {
                    continue;
                }
                for (String part : TOPIC_SPLIT.split(item)) {
                    String clean = normalize(part);
                    if (isValidTerm(clean)) {
                        terms.add(clean);
                    }
                }
            }
        }
        return Set.copyOf(terms);
    }

    /** 过滤在过多章节中高频出现的泛化词（保留各章自身标题词），按长度降序输出。 */
    public static Map<String, List<String>> filterByChapterFrequency(
            Map<String, Set<String>> termsByChapter, Map<String, Set<String>> titleTermsByChapter) {
        if (termsByChapter == null || termsByChapter.isEmpty()) {
            return Map.of();
        }
        Map<String, Integer> df = new LinkedHashMap<>();
        for (Set<String> terms : termsByChapter.values()) {
            if (terms == null) {
                continue;
            }
            for (String term : terms) {
                df.merge(term, 1, Integer::sum);
            }
        }
        int chapterCount = termsByChapter.size();
        int maxDf = chapterCount >= 4 ? Math.max(2, chapterCount / 3) : chapterCount;
        Comparator<String> longestFirst = Comparator.comparingInt(String::length).reversed()
                .thenComparing(Comparator.naturalOrder());

        Map<String, List<String>> result = new LinkedHashMap<>();
        for (Map.Entry<String, Set<String>> entry : termsByChapter.entrySet()) {
            String chapter = entry.getKey();
            Set<String> titles = titleTermsByChapter == null
                    ? Set.of() : titleTermsByChapter.getOrDefault(chapter, Set.of());
            List<String> kept = new ArrayList<>();
            if (entry.getValue() != null) {
                for (String term : entry.getValue()) {
                    if (df.getOrDefault(term, 0) <= maxDf || titles.contains(term)) {
                        kept.add(term);
                    }
                }
            }
            kept.sort(longestFirst);
            result.put(chapter, List.copyOf(kept));
        }
        return result;
    }

    /** 用章节关键词列表匹配多个文本片段，做非包含去重避免同一考点重复计分。 */
    public List<String> matchKeywords(List<String> keywords, String... texts) {
        if (keywords == null || keywords.isEmpty() || texts == null || texts.length == 0) {
            return List.of();
        }
        StringBuilder joined = new StringBuilder();
        for (String text : texts) {
            String normText = normalize(text);
            if (!normText.isEmpty()) {
                if (!joined.isEmpty()) {
                    joined.append('|');
                }
                joined.append(normText);
            }
        }
        if (joined.isEmpty()) {
            return List.of();
        }
        String haystack = joined.toString();
        Set<String> distinct = new LinkedHashSet<>();
        for (String kw : keywords) {
            String normKw = normalize(kw);
            if (isValidTerm(normKw)) {
                distinct.add(normKw);
            }
        }
        List<String> sorted = new ArrayList<>(distinct);
        sorted.sort(Comparator.comparingInt(String::length).reversed()
                .thenComparing(Comparator.naturalOrder()));

        List<String> matched = new ArrayList<>();
        for (String term : sorted) {
            if (!haystack.contains(term)) {
                continue;
            }
            boolean subsumed = false;
            for (String longer : matched) {
                if (longer.contains(term)) {
                    subsumed = true;
                    break;
                }
            }
            if (!subsumed) {
                matched.add(term);
            }
        }
        return List.copyOf(matched);
    }

    /** 合并两组已命中的关键词并做非包含去重，保持长词优先。 */
    public static List<String> mergeNonSubsumed(List<String> primary, List<String> secondary) {
        Set<String> all = new LinkedHashSet<>();
        if (primary != null) {
            for (String term : primary) {
                if (term != null && !term.isBlank()) {
                    all.add(term);
                }
            }
        }
        if (secondary != null) {
            for (String term : secondary) {
                if (term != null && !term.isBlank()) {
                    all.add(term);
                }
            }
        }
        List<String> sorted = new ArrayList<>(all);
        sorted.sort(Comparator.comparingInt(String::length).reversed()
                .thenComparing(Comparator.naturalOrder()));
        List<String> kept = new ArrayList<>();
        for (String term : sorted) {
            boolean subsumed = false;
            for (String longer : kept) {
                if (longer.contains(term)) {
                    subsumed = true;
                    break;
                }
            }
            if (!subsumed) {
                kept.add(term);
            }
        }
        return List.copyOf(kept);
    }

    private static List<String> candidates(String chapterName) {
        String value = chapterName == null ? "" : chapterName;
        value = PAREN_BLOCK.matcher(CHAPTER_PREFIX.matcher(value).replaceFirst("")).replaceAll("");
        List<String> result = new ArrayList<>();
        for (String part : value.split("[\\s，,、：:·\\-]+")) {
            String clean = normalize(part);
            if (!clean.isBlank()) {
                result.add(clean);
            }
        }
        return result;
    }

    public static String normalize(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        String mapped = value.replace('⻆', '角').replace('⻓', '长').replace('⻜', '飞');
        String nfkc = Normalizer.normalize(mapped, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return PUNCT_AND_SPACE.matcher(nfkc).replaceAll("");
    }
}