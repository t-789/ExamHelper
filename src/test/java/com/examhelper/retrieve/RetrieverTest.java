package com.examhelper.retrieve;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.model.Models.ChunkRow;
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

    private static ChunkRow chunk(String id, String documentId, int seq, int locStart,
                                  String priority) {
        return new ChunkRow(id, documentId, "course", seq, locStart, locStart, "SLIDE",
                "h", "text-" + id, 10, "summary", priority);
    }
}