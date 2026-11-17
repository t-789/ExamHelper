package com.examhelper.agent;

import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.DocumentRow;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 知识地图（规则版）：用相对路径推断章节树。
 * - 全部文件位于同一子目录时，用文件名（去扩展名）作为章节，并按文件名前导章节号排序；
 * - 文件分散在多个子目录时，取子目录第一级作为章节；
 * - 只有单个文件的子目录仍取子目录名，避免把课程名退化成文件名。
 * 章节名会做展示归一（去日期、版本尾缀，补「第N章」），不需要为此消耗 token。
 */
public final class KnowledgeMap {

    private static final Pattern CHAPTER_LABEL = Pattern.compile("^第\\s*([一二三四五六七八九十\\d]+)\\s*章");
    private static final Pattern CHAP_NAME = Pattern.compile("(?i)^chap(\\d+)[-_\\s]*(.*)$");
    private static final Pattern LEADING_NUMBER = Pattern.compile("^(\\d{1,2})(?=[^\\d-])");

    public record Chapter(String name, List<DocumentRow> documents, List<ChunkRow> chunks) {
        public int estTokens() {
            return chunks.stream().mapToInt(ChunkRow::estTokens).sum();
        }
    }

    private KnowledgeMap() {
    }

    public static List<Chapter> build(List<DocumentRow> documents, List<ChunkRow> chunks) {
        return build(documents, chunks, false);
    }

    /** 复习正文只取教学资料；索引知识地图仍保留试卷/练习，供考试蓝图使用。 */
    public static List<Chapter> buildReview(List<DocumentRow> documents, List<ChunkRow> chunks) {
        return build(documents, chunks, true);
    }

    private static List<Chapter> build(List<DocumentRow> documents, List<ChunkRow> chunks,
                                       boolean lectureOnly) {
        Map<String, Integer> dirCounts = new LinkedHashMap<>();
        int validTotal = 0;
        for (DocumentRow doc : documents) {
            if (!extractable(doc)) {
                continue;
            }
            validTotal++;
            dirCounts.merge(parentDir(doc.relPath()), 1, Integer::sum);
        }

        Map<String, List<DocumentRow>> docsByChapter = new LinkedHashMap<>();
        Map<String, List<ChunkRow>> chunksByChapter = new LinkedHashMap<>();
        List<String> order = new ArrayList<>();
        Map<String, String> chapterOfDoc = new LinkedHashMap<>();

        for (DocumentRow doc : documents) {
            if (!extractable(doc) || (lectureOnly && !usable(doc))) {
                continue;
            }
            String name = normalizeChapterName(chapterName(doc.relPath(), dirCounts, validTotal));
            chapterOfDoc.put(doc.id(), name);
            if (!docsByChapter.containsKey(name)) {
                docsByChapter.put(name, new ArrayList<>());
                order.add(name);
            }
            docsByChapter.get(name).add(doc);
        }

        for (ChunkRow c : chunks) {
            String chapter = chapterOfDoc.get(c.documentId());
            if (chapter == null) {
                continue;
            }
            chunksByChapter.computeIfAbsent(chapter, k -> new ArrayList<>()).add(c);
        }

        List<Chapter> result = new ArrayList<>();
        for (String name : order) {
            List<ChunkRow> list = chunksByChapter.getOrDefault(name, List.of());
            if (list.isEmpty()) {
                continue;
            }
            result.add(new Chapter(name, docsByChapter.get(name), list));
        }
        result.sort(Comparator
                .comparingInt((Chapter c) -> chapterNumber(c.name()) > 0 ? 0 : 1)
                .thenComparingInt(c -> {
                    int number = chapterNumber(c.name());
                    return number > 0 ? number : 0;
                }));
        return result;
    }

    private static boolean extractable(DocumentRow doc) {
        return !"SKIPPED".equals(doc.status()) && !"ERROR".equals(doc.status())
                && !"LOW_TEXT".equals(doc.status());
    }

    private static boolean usable(DocumentRow doc) {
        String role = doc.role();
        return (role == null || role.isBlank() || "LECTURE".equals(role)) && extractable(doc);
    }

    private static String parentDir(String relPath) {
        int slash = relPath.lastIndexOf('/');
        return slash < 0 ? "" : relPath.substring(0, slash);
    }

    static String chapterName(String relPath) {
        return chapterName(relPath, Map.of(), 0);
    }

    static String chapterName(String relPath, Map<String, Integer> dirCounts, int validTotal) {
        String[] parts = relPath.split("/");
        String fileName = parts[parts.length - 1];
        String stem = fileName.replaceAll("\\.[^.]+$", "");
        if (parts.length >= 2) {
            String dir = parts[parts.length - 2];
            boolean allInOneDir = validTotal >= 2 && dirCounts.getOrDefault(dir, 0) == validTotal;
            return allInOneDir ? stem : dir;
        }
        return stem;
    }

    /** 解析章节号：第3章 / 第三章 / chap3 / 3真空中的静电场；无号返回 0。 */
    public static int chapterNumber(String name) {
        if (name == null || name.isBlank()) {
            return 0;
        }
        String value = name.strip();
        Matcher label = CHAPTER_LABEL.matcher(value);
        if (label.find()) {
            return number(label.group(1));
        }
        Matcher chap = CHAP_NAME.matcher(value);
        if (chap.matches()) {
            return number(chap.group(1));
        }
        Matcher leading = LEADING_NUMBER.matcher(value);
        if (leading.find()) {
            return number(leading.group(1));
        }
        return 0;
    }

    /** 展示用章节名归一：3真空中的静电场-大物D-250324 → 第3章 真空中的静电场。 */
    public static String normalizeChapterName(String name) {
        if (name == null || name.isBlank()) {
            return "未命名章节";
        }
        String value = name.strip();
        int number = chapterNumber(value);
        if (number <= 0) {
            return cleanTitle(value);
        }
        String rest = cleanTitle(stripLeadingChapter(value));
        return chapterLabel(number) + suffix(rest);
    }

    private static String stripLeadingChapter(String value) {
        Matcher label = CHAPTER_LABEL.matcher(value);
        if (label.find()) {
            return value.substring(label.end());
        }
        Matcher chap = CHAP_NAME.matcher(value);
        if (chap.matches()) {
            return chap.group(2);
        }
        Matcher leading = LEADING_NUMBER.matcher(value);
        if (leading.find()) {
            return value.substring(leading.end());
        }
        return value;
    }

    private static String cleanTitle(String title) {
        String text = title.strip();
        text = text.replaceAll("《([^》]*)》", "$1");
        text = text.replaceAll("[（(]\\s*\\d+\\s*[)）]", "");
        text = text.replaceAll("[-_\\s]*(?:19|20)?\\d{6,8}\\s*$", "");
        text = text.replaceAll("[-_\\s]*大物\\s*[A-Za-z]?\\s*$", "");
        text = text.replaceAll("[-_\\s]+$", "");
        return text.strip();
    }

    private static int number(String text) {
        String value = text == null ? "" : text.strip();
        if (value.isEmpty()) {
            return 0;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ignored) {
            // 中文数字
        }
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

    private static String chapterLabel(int number) {
        String[] digits = {"零", "一", "二", "三", "四", "五", "六", "七", "八", "九", "十"};
        String n;
        if (number <= 10) {
            n = digits[number];
        } else if (number < 20) {
            n = "十" + digits[number - 10];
        } else {
            n = digits[number / 10] + "十" + (number % 10 == 0 ? "" : digits[number % 10]);
        }
        return "第" + n + "章";
    }

    private static String suffix(String rest) {
        return rest == null || rest.isBlank() ? "" : " " + rest.strip();
    }
}