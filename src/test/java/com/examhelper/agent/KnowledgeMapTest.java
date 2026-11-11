package com.examhelper.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.DocumentRow;
import java.util.List;
import org.junit.jupiter.api.Test;

class KnowledgeMapTest {

    @Test
    void groupsBySubDirectoryWhenPresent() {
        List<DocumentRow> docs = List.of(
                doc("d1", "prob/chap1-概率基础/1第一节.ppt"),
                doc("d2", "prob/chap1-概率基础/2第二节.ppt"),
                doc("d3", "prob/chap2-随机变量/1第一节.ppt")
        );
        List<ChunkRow> chunks = List.of(chunk("c1", "d1"), chunk("c2", "d2"), chunk("c3", "d3"));

        List<KnowledgeMap.Chapter> chapters = KnowledgeMap.build(docs, chunks);

        assertEquals(2, chapters.size());
        assertEquals("chap1-概率基础", chapters.get(0).name());
        assertEquals(2, chapters.get(0).chunks().size());
        assertEquals("chap2-随机变量", chapters.get(1).name());
    }

    @Test
    void fallsBackToFileNameWhenNoSubDirectory() {
        List<DocumentRow> docs = List.of(
                doc("d1", "第二章.pptx"),
                doc("d2", "第三章.pptx")
        );
        List<ChunkRow> chunks = List.of(chunk("c1", "d1"), chunk("c2", "d2"));

        List<KnowledgeMap.Chapter> chapters = KnowledgeMap.build(docs, chunks);

        assertEquals(List.of("第二章", "第三章"),
                chapters.stream().map(KnowledgeMap.Chapter::name).toList());
    }

    @Test
    void ignoresSkippedAndLowTextDocuments() {
        List<DocumentRow> docs = List.of(
                new DocumentRow("d1", "c", "a.ppt", "ppt", "LECTURE", 3, 100, 80, 0, "", "OK", 56, 2, 0),
                new DocumentRow("d2", "c", "b.pdf", "pdf", "LECTURE", 100, 0, 0, 100, "扫描版", "LOW_TEXT", 0, 0, 0),
                new DocumentRow("d3", "c", "x.java", "java", "OTHER", 0, 0, 0, 0, "白名单", "SKIPPED", 0, 0, 0)
        );
        List<KnowledgeMap.Chapter> chapters = KnowledgeMap.build(docs,
                List.of(chunk("c1", "d1")));
        assertEquals(1, chapters.size());
        assertTrue(chapters.get(0).documents().stream()
                .allMatch(d -> "OK".equals(d.status())));
    }

    private static DocumentRow doc(String id, String path) {
        return new DocumentRow(id, "course", path, "ppt", "LECTURE", 1, 100, 90, 0, "", "OK", 63, 0, 0);
    }

    private static ChunkRow chunk(String id, String docId) {
        return new ChunkRow(id, docId, "course", 0, 1, 1, "SLIDE", "h", "text", 10, "summary", "必会");
    }
}