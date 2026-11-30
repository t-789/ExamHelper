package com.examhelper.retrieve;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.model.Models.ChunkRow;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class RetrieverTest {

    @Test
    void coversEachSectionBeforeFillingRemainingSlots() {
        List<ChunkRow> chunks = List.of(
                chunk("c1", "d1", 1, 10, "必会"),
                chunk("c2", "d1", 2, 11, "必会"),
                chunk("c3", "d2", 3, 12, "必会"),
                chunk("c4", "d3", 4, 13, "了解")
        );

        Retriever.Result result = Retriever.selectWithSectionCoverage(chunks, Set.of(), 10000, 3);

        assertEquals(3, result.chunks().size());
        assertEquals(Set.of("d1", "d2", "d3"),
                result.chunks().stream().map(ChunkRow::documentId)
                        .collect(java.util.stream.Collectors.toSet()));
    }

    @Test
    void skipsSameLocationWithinOneSection() {
        List<ChunkRow> chunks = List.of(
                chunk("c1", "d1", 1, 10, "必会"),
                chunk("c2", "d1", 2, 10, "必会"),
                chunk("c3", "d2", 3, 12, "必会")
        );

        Retriever.Result result = Retriever.selectWithSectionCoverage(chunks, Set.of(), 10000, 4);

        assertEquals(2, result.chunks().size());
        assertEquals(2, result.chunks().stream().map(ChunkRow::documentId).distinct().count());
    }

    @Test
    void keepsBudgetLimit() {
        List<ChunkRow> chunks = List.of(
                chunk("c1", "d1", 1, 10, "必会"),
                chunk("c2", "d2", 2, 11, "必会"),
                chunk("c3", "d3", 3, 12, "必会")
        );

        Retriever.Result result = Retriever.selectWithSectionCoverage(chunks, Set.of(), 25, 3);

        assertEquals(2, result.chunks().size());
        assertTrue(result.estTokens() <= 25);
    }

    @Test
    void coversFrontMiddleBackBucketsAndReturnsInReadingOrder() {
        // 18 chunks: 3 buckets (0-5, 6-11, 12-17)
        // Put high-priority blocks in front, medium in back, and ensure all 3 buckets are covered
        List<ChunkRow> chunks = new ArrayList<>();
        for (int i = 0; i < 18; i++) {
            String priority = i < 6 ? "必会" : "了解";
            chunks.add(new ChunkRow("c" + i, "d1", "course", i, i + 1, i + 1, "PAGE",
                    "h", "内容-" + i, 100, "摘要-" + i + "-唯一描述", priority));
        }

        Retriever.Result result = Retriever.selectWithSectionCoverage(chunks, Set.of(), 10000, 5);

        assertEquals(5, result.chunks().size());
        // Must have at least one chunk in front [1..6], middle [7..12], back [13..18]
        assertTrue(result.chunks().stream().anyMatch(c -> c.locStart() >= 1 && c.locStart() <= 6),
                "应覆盖前半部分");
        assertTrue(result.chunks().stream().anyMatch(c -> c.locStart() >= 7 && c.locStart() <= 12),
                "应覆盖中间部分");
        assertTrue(result.chunks().stream().anyMatch(c -> c.locStart() >= 13 && c.locStart() <= 18),
                "应覆盖后半部分");
        // Verify strictly ascending reading order
        for (int i = 1; i < result.chunks().size(); i++) {
            assertTrue(result.chunks().get(i).locStart() > result.chunks().get(i - 1).locStart(),
                    "返回顺序应按页码升序排列");
        }
    }

    @Test
    void boostsMethodAndFormulaTermsInScore() {
        ChunkRow plain = new ChunkRow("c1", "d1", "course", 0, 1, 1, "PAGE", "h",
                "一段背景介绍", 10, "s", "了解");
        ChunkRow method = new ChunkRow("c2", "d1", "course", 1, 2, 2, "PAGE", "h",
                "三要素法求解步骤与适用条件", 10, "s", "了解");
        assertTrue(Retriever.score(method, Set.of()) > Retriever.score(plain, Set.of()));
    }

    private static ChunkRow chunk(String id, String documentId, int seq, int locStart,
                                  String priority) {
        return new ChunkRow(id, documentId, "course", seq, locStart, locStart, "SLIDE",
                "h", "text-" + id, 10, "summary-" + id, priority);
    }
}
