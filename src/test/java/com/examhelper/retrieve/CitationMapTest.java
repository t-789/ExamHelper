package com.examhelper.retrieve;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.examhelper.model.Models.ChunkRow;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CitationMapTest {

    @Test
    void mapsSlotsToChunkIds() {
        CitationMap map = CitationMap.of(List.of(chunk("c1"), chunk("c2")));
        assertEquals("c1", map.chunkId("S1"));
        assertEquals("c2", map.chunkId("S2"));
        assertEquals("S2", map.slot("c2"));
    }

    @Test
    void survivesChunkOrderChange() {
        CitationMap map = CitationMap.ofMap(Map.of("S1", "c1", "S2", "c2"));
        assertEquals("c1", map.chunkId("S1"));
        assertEquals(2, map.size());
    }

    @Test
    void returnsNullForMissingOrOutOfRangeSlot() {
        CitationMap map = CitationMap.of(List.of(chunk("c1")));
        assertNull(map.chunkId("S2"));
        assertNull(map.chunkId(null));
        assertNull(map.chunkId("S99"));
    }

    @Test
    void chunkIdToSlotIsStableForDuplicates() {
        CitationMap map = CitationMap.of(List.of(chunk("c1"), chunk("c1")));
        assertEquals("S1", map.slot("c1"));
    }

    private static ChunkRow chunk(String id) {
        return new ChunkRow(id, "d1", "course", 0, 1, 1, "SLIDE", "h",
                "text", 10, "summary", "必会");
    }
}