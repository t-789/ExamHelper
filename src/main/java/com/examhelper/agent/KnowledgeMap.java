package com.examhelper.agent;

import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.DocumentRow;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识地图（规则版）：用相对路径推断章节树。
 * - 若文件位于子目录，取子目录第一级作为章节；
 * - 若文件都在同一目录，用文件名（去扩展名）作为章节。
 * 章节名本身就是重要的学习线索，不需要为此消耗 token。
 */
public final class KnowledgeMap {

    public record Chapter(String name, List<DocumentRow> documents, List<ChunkRow> chunks) {
        public int estTokens() {
            return chunks.stream().mapToInt(ChunkRow::estTokens).sum();
        }
    }

    private KnowledgeMap() {
    }

    public static List<Chapter> build(List<DocumentRow> documents, List<ChunkRow> chunks) {
        Map<String, String> chapterOfDoc = new LinkedHashMap<>();
        List<String> order = new ArrayList<>();
        Map<String, List<DocumentRow>> docsByChapter = new LinkedHashMap<>();

        for (DocumentRow doc : documents) {
            if ("SKIPPED".equals(doc.status()) || "ERROR".equals(doc.status())
                    || "LOW_TEXT".equals(doc.status())) {
                continue;
            }
            String chapter = chapterName(doc.relPath());
            chapterOfDoc.put(doc.id(), chapter);
            if (!docsByChapter.containsKey(chapter)) {
                docsByChapter.put(chapter, new ArrayList<>());
                order.add(chapter);
            }
            docsByChapter.get(chapter).add(doc);
        }

        Map<String, List<ChunkRow>> chunksByChapter = new LinkedHashMap<>();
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
        return result;
    }

    static String chapterName(String relPath) {
        String[] parts = relPath.split("/");
        String fileName = parts[parts.length - 1];
        String stem = fileName.replaceAll("\\.[^.]+$", "");
        if (parts.length >= 2) {
            return parts[parts.length - 2];
        }
        return stem;
    }

    /** 展示用章节名归一：chap2-一维随机变量 → 第二章 一维随机变量。 */
    public static String normalizeChapterName(String name) {
        if (name == null || name.isBlank()) {
            return "未命名章节";
        }
        java.util.regex.Matcher chap = java.util.regex.Pattern
                .compile("(?i)^chap(\\d+)[-_\\s]*(.*)$").matcher(name.strip());
        if (chap.matches()) {
            return chapterLabel(Integer.parseInt(chap.group(1))) + suffix(chap.group(2));
        }
        java.util.regex.Matcher chinese = java.util.regex.Pattern
                .compile("^第\\s*(\\d+)\\s*章\\s*(.*)$").matcher(name.strip());
        if (chinese.matches()) {
            return chapterLabel(Integer.parseInt(chinese.group(1))) + suffix(chinese.group(2));
        }
        return name.strip();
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