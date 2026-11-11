package com.examhelper.retrieve;

import com.examhelper.model.Models.ChunkRow;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 出处槽位与 chunkId 的显式绑定。Writer 看到的 S1..Sn 在这里一次性固定，
 * 后续任何重排、丢块或重试都不会改变映射，避免"按下标猜"导致错页。
 */
public final class CitationMap {

    private final Map<String, String> slotToChunk;

    private CitationMap(Map<String, String> slotToChunk) {
        this.slotToChunk = slotToChunk;
    }

    public static CitationMap of(List<ChunkRow> chunks) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < chunks.size(); i++) {
            map.put("S" + (i + 1), chunks.get(i).id());
        }
        return new CitationMap(map);
    }

    public static CitationMap ofMap(Map<String, String> map) {
        return new CitationMap(new LinkedHashMap<>(map == null ? Map.of() : map));
    }

    /** slot 形如 S1；越界或未知返回 null。 */
    public String chunkId(String slot) {
        if (slot == null) {
            return null;
        }
        return slotToChunk.get(slot.strip());
    }

    public String slot(String chunkId) {
        for (Map.Entry<String, String> e : slotToChunk.entrySet()) {
            if (e.getValue().equals(chunkId)) {
                return e.getKey();
            }
        }
        return null;
    }

    public Map<String, String> asMap() {
        return Map.copyOf(slotToChunk);
    }

    public int size() {
        return slotToChunk.size();
    }
}