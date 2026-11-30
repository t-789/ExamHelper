package com.examhelper.review;

import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.write.MarkdownMathRenderer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 规则质检 R1–R6。只读 html 与槽位映射，不修改正文。
 * R1/R3/R4/R6 为致命项（可触发一次重写），R2/R5 为警告。
 */
public final class ReviewRules {

    private static final Pattern CITATION = Pattern.compile("\\[S(\\d+)]");
    private static final Pattern H3 = Pattern.compile("(?is)<h3[^>]*>(.*?)</h3>");
    private static final Pattern H2_H3 = Pattern.compile("(?is)<h[23][^>]*>.*?</h[23]>");
    private static final Pattern BADGE = Pattern.compile("(?i)class\\s*=\\s*\"[^\"]*badge[^\"]*\"");
    private static final Pattern PLACEHOLDER = Pattern.compile(
            "\\{\\{[^}]*}}|\\[待补充]|<章节内容>|\\bTODO\\b");
    private static final Pattern TAG = Pattern.compile("(?is)<[^>]+>");
    private static final int BADGE_WINDOW_BEFORE = 100;
    private static final int BADGE_WINDOW_AFTER = 300;
    private static final int MIN_BODY_CHARS = 10;

    private ReviewRules() {
    }

    public static List<ReviewFinding> check(String chapter, String html,
                                            Map<String, String> slotToChunk,
                                            Function<String, ChunkRow> chunkLookup,
                                            Function<String, DocumentRow> docLookup) {
        List<ReviewFinding> findings = new ArrayList<>();
        String body = html == null ? "" : html;
        Map<String, String> mapped = slotToChunk == null ? Map.of() : slotToChunk;
        Set<String> used = usedSlots(body);

        checkUnmapped(chapter, used, mapped, findings);
        checkUnusedCitations(chapter, used, mapped, findings);
        checkHasSource(chapter, used, mapped, chunkLookup, findings);
        checkLocations(chapter, used, mapped, chunkLookup, docLookup, findings);
        checkStructure(chapter, body, findings);
        checkPlaceholder(chapter, body, findings);
        return findings;
    }

    private static Set<String> usedSlots(String html) {
        Set<String> used = new LinkedHashSet<>();
        Matcher m = CITATION.matcher(html);
        while (m.find()) {
            used.add("S" + m.group(1));
        }
        return used;
    }

    /** R1：正文引用了 citations 中不存在的槽位。 */
    private static void checkUnmapped(String chapter, Set<String> used, Map<String, String> mapped,
                                      List<ReviewFinding> findings) {
        for (String slot : used) {
            if (!mapped.containsKey(slot)) {
                findings.add(ReviewFinding.rule("R1", ReviewFinding.FATAL, slot,
                        "章节「" + chapter + "」引用了未映射的槽位 " + slot));
            }
        }
    }

    /** R2：citations 声明了正文没有用到的槽位。 */
    private static void checkUnusedCitations(String chapter, Set<String> used,
                                             Map<String, String> mapped,
                                             List<ReviewFinding> findings) {
        for (String slot : mapped.keySet()) {
            if (!used.contains(slot)) {
                findings.add(ReviewFinding.rule("R2", ReviewFinding.WARNING, slot,
                        "章节「" + chapter + "」的 citations 槽位 " + slot + " 未在正文使用"));
            }
        }
    }

    /** R3：本章没有任何可解析的出处。 */
    private static void checkHasSource(String chapter, Set<String> used, Map<String, String> mapped,
                                       Function<String, ChunkRow> chunkLookup,
                                       List<ReviewFinding> findings) {
        boolean valid = false;
        for (String slot : used) {
            String chunkId = mapped.get(slot);
            if (chunkId != null && chunkLookup.apply(chunkId) != null) {
                valid = true;
                break;
            }
        }
        if (!valid) {
            findings.add(ReviewFinding.rule("R3", ReviewFinding.FATAL, null,
                    "章节「" + chapter + "」没有任何有效出处"));
        }
    }

    /** R4：出处缺文件、页码/张号等定位信息。 */
    private static void checkLocations(String chapter, Set<String> used, Map<String, String> mapped,
                                       Function<String, ChunkRow> chunkLookup,
                                       Function<String, DocumentRow> docLookup,
                                       List<ReviewFinding> findings) {
        for (String slot : used) {
            String chunkId = mapped.get(slot);
            if (chunkId == null) {
                continue;
            }
            ChunkRow chunk = chunkLookup.apply(chunkId);
            if (chunk == null) {
                findings.add(ReviewFinding.rule("R4", ReviewFinding.FATAL, slot,
                        "章节「" + chapter + "」的出处 " + slot + " 指向的材料不存在"));
                continue;
            }
            DocumentRow doc = docLookup.apply(chunk.documentId());
            if (doc == null || doc.relPath() == null || doc.relPath().isBlank()) {
                findings.add(ReviewFinding.rule("R4", ReviewFinding.FATAL, slot,
                        "章节「" + chapter + "」的出处 " + slot + " 缺少文件名"));
            } else if (chunk.locStart() <= 0) {
                findings.add(ReviewFinding.rule("R4", ReviewFinding.FATAL, slot,
                        "章节「" + chapter + "」的出处 " + slot + " 缺少页码/张号"));
            }
        }
    }

    /** R5：知识点缺优先级标签或缺少必要结构（h3）。 */
    private static void checkStructure(String chapter, String body, List<ReviewFinding> findings) {
        Matcher m = H3.matcher(body);
        boolean any = false;
        Map<String, Integer> missing = new LinkedHashMap<>();
        while (m.find()) {
            any = true;
            int start = Math.max(0, m.start() - BADGE_WINDOW_BEFORE);
            int end = Math.min(body.length(), m.end() + BADGE_WINDOW_AFTER);
            if (!BADGE.matcher(body.substring(start, end)).find()) {
                String title = TAG.matcher(m.group(1)).replaceAll("").strip();
                missing.merge(title.isBlank() ? "(无标题)" : title, 1, Integer::sum);
            }
        }
        if (!any) {
            findings.add(ReviewFinding.rule("R5", ReviewFinding.WARNING, null,
                    "章节「" + chapter + "」缺少知识点结构（h3）"));
            return;
        }
        for (String title : missing.keySet()) {
            findings.add(ReviewFinding.rule("R5", ReviewFinding.WARNING, null,
                    "章节「" + chapter + "」的知识点「" + title + "」缺少优先级标签"));
        }
    }

    /** R6：残留模板占位符，或去掉标题后正文为空。 */
    private static void checkPlaceholder(String chapter, String body, List<ReviewFinding> findings) {
        String nonMath = MarkdownMathRenderer.stripMath(body);
        if (PLACEHOLDER.matcher(nonMath).find()) {
            findings.add(ReviewFinding.rule("R6", ReviewFinding.FATAL, null,
                    "章节「" + chapter + "」残留模板占位符"));
            return;
        }
        String text = TAG.matcher(H2_H3.matcher(body).replaceAll("")).replaceAll("")
                .replaceAll("\\s+", "");
        if (text.length() < MIN_BODY_CHARS) {
            findings.add(ReviewFinding.rule("R6", ReviewFinding.FATAL, null,
                    "章节「" + chapter + "」内容为空或过短"));
        }
    }
}