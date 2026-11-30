package com.examhelper.retrieve;

import com.examhelper.model.Models.ChunkRow;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 材料打包：知识地图块为主、关键词命中补位，去重后按覆盖策略装入预算。
 * 同一 documentId + locStart 只保留一条，最终按阅读顺序返回。
 */
public final class Retriever {

    private static final Pattern CJK_RUN = Pattern.compile("[\\u4e00-\\u9fa5]{2,}");
    private static final Set<String> STOP = Set.of("帮我", "整理", "一份", "复习", "提纲", "练习",
            "知识", "识点", "重点", "内容", "生成", "需要", "所有", "这些", "什么", "怎么", "可以",
            "章节", "只复", "一下", "这门", "这门课");
    private static final List<String> METHOD_TERMS = List.of(
            "推导", "步骤", "方法", "例题", "条件", "适用", "注意");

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
     * 三阶段分节覆盖：
     * 1. 跨文件保底（每个 documentId 至少 1 块）；
     * 2. 长文档内前/中/后分段均匀覆盖；
     * 3. 剩余名额按全局打分补齐；
     * 最终恢复文档出现顺序 + 页码升序，保证上下文按教学主线连贯展开。
     */
    public static Result selectWithSectionCoverage(List<ChunkRow> candidates, Set<String> keywords,
                                                   int budget, int maxChunks) {
        if (candidates == null || candidates.isEmpty()) {
            return new Result(List.of(), 0);
        }
        int limit = Math.max(1, maxChunks);
        Map<String, Integer> docOrder = new HashMap<>();
        Map<String, List<ChunkRow>> byDoc = new LinkedHashMap<>();
        Map<String, Integer> scores = new HashMap<>();
        for (ChunkRow c : candidates) {
            docOrder.putIfAbsent(c.documentId(), docOrder.size());
            byDoc.computeIfAbsent(c.documentId(), k -> new ArrayList<>()).add(c);
            scores.put(c.id(), score(c, keywords));
        }

        Comparator<ChunkRow> readingOrder = Comparator
                .comparingInt((ChunkRow c) -> docOrder.getOrDefault(c.documentId(), Integer.MAX_VALUE))
                .thenComparingInt(ChunkRow::locStart)
                .thenComparingInt(ChunkRow::seq);

        for (List<ChunkRow> list : byDoc.values()) {
            list.sort(Comparator.comparingInt(ChunkRow::locStart).thenComparingInt(ChunkRow::seq));
        }

        List<ChunkRow> picked = new ArrayList<>();
        Set<String> pickedIds = new HashSet<>();
        Set<String> positions = new HashSet<>();
        Set<String> pickedSummaries = new HashSet<>();
        int total = 0;

        // 阶段 1：跨文件保底
        for (List<ChunkRow> docChunks : byDoc.values()) {
            if (picked.size() >= limit) {
                break;
            }
            ChunkRow best = bestEligible(docChunks, scores, pickedIds, positions, pickedSummaries,
                    total, budget, !picked.isEmpty(), false);
            if (best != null) {
                picked.add(best);
                pickedIds.add(best.id());
                positions.add(location(best));
                addSummaryKey(pickedSummaries, best);
                total += best.estTokens();
            }
        }

        // 阶段 2：长文档内前/中/后分段均匀覆盖
        if (picked.size() < limit) {
            List<List<List<ChunkRow>>> docBuckets = new ArrayList<>();
            int maxBuckets = 0;
            for (List<ChunkRow> docChunks : byDoc.values()) {
                int n = docChunks.size();
                if (n < 6) {
                    continue;
                }
                int bucketCount = n <= 15 ? 2 : (n <= 35 ? 3 : 4);
                List<List<ChunkRow>> buckets = new ArrayList<>(bucketCount);
                for (int b = 0; b < bucketCount; b++) {
                    int start = (int) ((long) b * n / bucketCount);
                    int end = (int) ((long) (b + 1) * n / bucketCount);
                    buckets.add(docChunks.subList(start, end));
                }
                docBuckets.add(buckets);
                maxBuckets = Math.max(maxBuckets, bucketCount);
            }
            for (int b = 0; b < maxBuckets && picked.size() < limit; b++) {
                for (List<List<ChunkRow>> buckets : docBuckets) {
                    if (picked.size() >= limit) {
                        break;
                    }
                    if (b >= buckets.size()) {
                        continue;
                    }
                    List<ChunkRow> bucket = buckets.get(b);
                    if (bucketHasPicked(bucket, pickedIds)) {
                        continue;
                    }
                    ChunkRow chosen = bestEligible(bucket, scores, pickedIds, positions,
                            pickedSummaries, total, budget, !picked.isEmpty(), true);
                    if (chosen == null) {
                        chosen = bestEligible(bucket, scores, pickedIds, positions,
                                pickedSummaries, total, budget, !picked.isEmpty(), false);
                    }
                    if (chosen != null) {
                        picked.add(chosen);
                        pickedIds.add(chosen.id());
                        positions.add(location(chosen));
                        addSummaryKey(pickedSummaries, chosen);
                        total += chosen.estTokens();
                    }
                }
            }
        }

        // 阶段 3：剩余名额按全局打分补齐
        if (picked.size() < limit) {
            List<ChunkRow> ranked = rank(candidates, keywords);
            for (ChunkRow c : ranked) {
                if (picked.size() >= limit) {
                    break;
                }
                if (pickedIds.contains(c.id()) || !positions.add(location(c))) {
                    continue;
                }
                if (!picked.isEmpty() && total + c.estTokens() > budget) {
                    continue;
                }
                picked.add(c);
                pickedIds.add(c.id());
                total += c.estTokens();
            }
        }

        picked.sort(readingOrder);
        return new Result(picked, total);
    }

    private static boolean bucketHasPicked(List<ChunkRow> bucket, Set<String> pickedIds) {
        for (ChunkRow c : bucket) {
            if (pickedIds.contains(c.id())) {
                return true;
            }
        }
        return false;
    }

    private static ChunkRow bestEligible(List<ChunkRow> pool, Map<String, Integer> scores,
                                         Set<String> pickedIds, Set<String> positions,
                                         Set<String> pickedSummaries, int currentTokens,
                                         int budget, boolean checkBudget,
                                         boolean avoidDuplicateSummary) {
        ChunkRow best = null;
        int bestScore = Integer.MIN_VALUE;
        for (ChunkRow c : pool) {
            if (pickedIds.contains(c.id()) || positions.contains(location(c))) {
                continue;
            }
            if (checkBudget && currentTokens + c.estTokens() > budget) {
                continue;
            }
            if (avoidDuplicateSummary) {
                String key = summaryKey(c);
                if (!key.isEmpty() && pickedSummaries.contains(key)) {
                    continue;
                }
            }
            int s = scores.getOrDefault(c.id(), 0);
            if (best == null || s > bestScore
                    || (s == bestScore && c.seq() < best.seq())) {
                best = c;
                bestScore = s;
            }
        }
        return best;
    }

    private static void addSummaryKey(Set<String> keys, ChunkRow chunk) {
        String key = summaryKey(chunk);
        if (!key.isEmpty()) {
            keys.add(key);
        }
    }

    private static String summaryKey(ChunkRow chunk) {
        String raw = chunk.summary() == null ? "" : chunk.summary().replaceAll("\\s+", "");
        return raw.length() >= 8 ? raw : "";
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
        for (String term : METHOD_TERMS) {
            if (text.contains(term)) {
                score += 3;
                break;
            }
        }
        return score;
    }
}
