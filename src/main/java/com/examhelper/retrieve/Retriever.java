package com.examhelper.retrieve;

import com.examhelper.model.Models.ChunkRow;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 材料打包：知识地图块为主、关键词命中补位，去重后按打分贪心装入预算。
 * 同一 documentId + locStart 只保留一条，槽位顺序稳定。
 */
public final class Retriever {

    private static final Pattern CJK_RUN = Pattern.compile("[\\u4e00-\\u9fa5]{2,}");
    private static final Set<String> STOP = Set.of("帮我", "整理", "一份", "复习", "提纲", "练习",
            "知识", "识点", "重点", "内容", "生成", "需要", "所有", "这些", "什么", "怎么", "可以",
            "章节", "只复", "一下", "这门", "这门课");

    public record Result(List<ChunkRow> chunks, int estTokens) {
        public List<String> chunkIds() {
            return chunks.stream().map(ChunkRow::id).toList();
        }
    }

    private Retriever() {
    }

    public static Result select(List<ChunkRow> candidates, Set<String> keywords, int budget,
                                int maxChunks) {
        List<ChunkRow> ranked = rank(candidates, keywords);
        List<ChunkRow> picked = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int total = 0;
        for (ChunkRow c : ranked) {
            if (picked.size() >= Math.max(1, maxChunks)) {
                break;
            }
            String key = c.documentId() + "#" + c.locStart();
            if (!seen.add(key)) {
                continue;
            }
            if (!picked.isEmpty() && total + c.estTokens() > budget) {
                continue;
            }
            picked.add(c);
            total += c.estTokens();
        }
        return new Result(picked, total);
    }

    /**
     * 有限分节覆盖：归并后的逻辑章可能包含多个小节（文件），先保证每个小节至少 1 块，
     * 再在剩余名额与预算内按原打分顺序补齐，避免只取到排在前面的小节。
     */
    public static Result selectWithSectionCoverage(List<ChunkRow> candidates, Set<String> keywords,
                                                   int budget, int maxChunks) {
        List<ChunkRow> ranked = rank(candidates, keywords);
        int limit = Math.max(1, maxChunks);
        Set<String> picked = new HashSet<>();
        Set<String> positions = new HashSet<>();
        Set<String> documents = new HashSet<>();
        int total = 0;
        for (ChunkRow c : ranked) {
            if (picked.size() >= limit) {
                break;
            }
            if (!documents.add(c.documentId())) {
                continue;
            }
            if (!positions.add(location(c))) {
                continue;
            }
            if (!picked.isEmpty() && total + c.estTokens() > budget) {
                continue;
            }
            picked.add(c.id());
            total += c.estTokens();
        }
        for (ChunkRow c : ranked) {
            if (picked.size() >= limit) {
                break;
            }
            if (picked.contains(c.id()) || !positions.add(location(c))) {
                continue;
            }
            if (!picked.isEmpty() && total + c.estTokens() > budget) {
                continue;
            }
            picked.add(c.id());
            total += c.estTokens();
        }
        List<ChunkRow> result = new ArrayList<>();
        for (ChunkRow c : ranked) {
            if (picked.contains(c.id())) {
                result.add(c);
            }
        }
        return new Result(result, total);
    }

    private static List<ChunkRow> rank(List<ChunkRow> candidates, Set<String> keywords) {
        List<ChunkRow> ranked = new ArrayList<>(candidates);
        ranked.sort(Comparator.comparingInt((ChunkRow c) -> score(c, keywords)).reversed()
                .thenComparingInt(ChunkRow::seq));
        return ranked;
    }

    private static String location(ChunkRow chunk) {
        return chunk.documentId() + "#" + chunk.locStart();
    }

    public static Set<String> keywords(String request) {
        Set<String> words = new java.util.LinkedHashSet<>();
        if (request == null) {
            return words;
        }
        Matcher m = CJK_RUN.matcher(request);
        while (m.find()) {
            String run = m.group();
            if (run.length() <= 6) {
                words.add(run);
            }
            for (int i = 0; i + 1 < run.length() && words.size() < 40; i++) {
                String bigram = run.substring(i, i + 2);
                if (!STOP.contains(bigram)) {
                    words.add(bigram);
                }
            }
        }
        return words;
    }

    static int score(ChunkRow chunk, Set<String> keywords) {
        String text = chunk.text() == null ? "" : chunk.text();
        int score = switch (chunk.priority() == null ? "了解" : chunk.priority()) {
            case "必会" -> 30;
            case "常考" -> 20;
            case "查表定位" -> 8;
            default -> 5;
        };
        for (String k : keywords) {
            if (text.contains(k)) {
                score += 6;
            }
        }
        if (text.contains("定义") || text.contains("定理")) {
            score += 4;
        }
        return score;
    }
}