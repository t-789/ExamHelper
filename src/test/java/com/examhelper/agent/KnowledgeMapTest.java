package com.examhelper.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.DocumentRow;
import java.util.List;
import org.junit.jupiter.api.Test;

class KnowledgeMapTest {

    @Test
    void keepsSubDirectoryWhenFilesAreSpreadAcrossDirectories() {
        List<DocumentRow> docs = List.of(
                doc("d1", "prob/chap1-概率基础/1第一节.ppt"),
                doc("d2", "prob/chap1-概率基础/2第二节.ppt"),
                doc("d3", "prob/chap2-随机变量/1第一节.ppt")
        );
        List<ChunkRow> chunks = List.of(chunk("c1", "d1"), chunk("c2", "d2"), chunk("c3", "d3"));

        List<KnowledgeMap.Chapter> chapters = KnowledgeMap.build(docs, chunks);

        assertEquals(2, chapters.size());
        assertEquals("第一章 概率基础", chapters.get(0).name());
        assertEquals(2, chapters.get(0).chunks().size());
        assertEquals("第二章 随机变量", chapters.get(1).name());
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
    void splitsChaptersByFileWhenAllFilesShareOneDirectory() {
        List<DocumentRow> docs = List.of(
                doc("d10", "大学物理/10光的衍射250602.pdf"),
                doc("d3", "大学物理/3真空中的静电场-大物D-250324.pdf"),
                doc("d6", "大学物理/6电磁感应260528.pdf")
        );
        List<ChunkRow> chunks = List.of(chunk("c10", "d10"), chunk("c3", "d3"), chunk("c6", "d6"));

        List<KnowledgeMap.Chapter> chapters = KnowledgeMap.build(docs, chunks);

        assertEquals(List.of("第三章 真空中的静电场", "第六章 电磁感应", "第十章 光的衍射"),
                chapters.stream().map(KnowledgeMap.Chapter::name).toList());
    }

    @Test
    void keepsDirectoryNameForSingleFileDirectory() {
        List<DocumentRow> docs = List.of(doc("d1", "prob/chap1-概率基础/1第一节.ppt"));
        List<ChunkRow> chunks = List.of(chunk("c1", "d1"));

        List<KnowledgeMap.Chapter> chapters = KnowledgeMap.build(docs, chunks);

        assertEquals("第一章 概率基础", chapters.get(0).name());
    }

    @Test
    void parsesChapterNumbersFromRawAndNormalizedName() {
        assertEquals(3, KnowledgeMap.chapterNumber("3真空中的静电场-大物D-250324"));
        assertEquals(3, KnowledgeMap.chapterNumber("第三章 真空中的静电场"));
        assertEquals(4, KnowledgeMap.chapterNumber("chap4-静电场"));
        assertEquals(10, KnowledgeMap.chapterNumber("10光的衍射250602"));
        assertEquals(0, KnowledgeMap.chapterNumber("2024-2025 第二学期 大学物理D 期末试卷"));
        assertEquals(0, KnowledgeMap.chapterNumber("25-26-2-大学物理D-期末"));
        assertEquals(0, KnowledgeMap.chapterNumber("力学习题课"));
    }

    @Test
    void normalizesDisplayNamesWithoutLosingChapterNumber() {
        assertEquals("第三章 真空中的静电场",
                KnowledgeMap.normalizeChapterName("3真空中的静电场-大物D-250324"));
        assertEquals("第二章 质点动力学",
                KnowledgeMap.normalizeChapterName("2质点动力学（2）20250305(1)"));
        assertEquals("第十章 光的衍射", KnowledgeMap.normalizeChapterName("10光的衍射250602"));
        assertEquals("大学物理D课程简介", KnowledgeMap.normalizeChapterName("《大学物理D》课程简介"));
        assertEquals("2024-2025 第二学期 大学物理D 期末试卷",
                KnowledgeMap.normalizeChapterName("2024-2025 第二学期 大学物理D 期末试卷"));
    }

    @Test
    void excludesExamAndHomeworkFromReviewChapters() {
        List<DocumentRow> docs = List.of(
                doc("d1", "大学物理/3真空中的静电场.pdf"),
                new DocumentRow("d2", "c", "大学物理/期末试卷.pdf", "pdf", "EXAM", 2, 100, 90, 0,
                        "", "OK", 63, 0, 0),
                new DocumentRow("d3", "c", "大学物理/力学习题课.pdf", "pdf", "HOMEWORK", 2, 100, 90, 0,
                        "", "OK", 63, 0, 0)
        );
        List<ChunkRow> chunks = List.of(chunk("c1", "d1"), chunk("c2", "d2"), chunk("c3", "d3"));
        List<KnowledgeMap.Chapter> chapters = KnowledgeMap.buildReview(docs, chunks);
        assertEquals(1, chapters.size());
        assertEquals("第三章 真空中的静电场", chapters.get(0).name());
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

    @Test
    void parsesSectionNumberedNames() {
        assertEquals(3, KnowledgeMap.chapterNumber("3-1 引言"));
        assertEquals(1, KnowledgeMap.sectionNumber("3-1 引言"));
        assertEquals("第三章 引言", KnowledgeMap.normalizeChapterName("3-1 引言"));
        assertEquals(0, KnowledgeMap.sectionNumber("3真空中的静电场"));
        assertEquals(0, KnowledgeMap.chapterNumber("25-26-2-大学物理D-期末"));
    }

    @Test
    void mergesSectionFilesIntoOneLogicalChapter() {
        List<DocumentRow> docs = List.of(
                doc("d1", "电路/3-1 引言.pdf"),
                doc("d2", "电路/3-2 换路定则.pdf"),
                doc("d3", "电路/3-7 一阶电路的三要素法.pdf")
        );
        List<ChunkRow> chunks = List.of(chunk("c1", "d1"), chunk("c2", "d2"), chunk("c3", "d3"));

        List<KnowledgeMap.Chapter> chapters = KnowledgeMap.build(docs, chunks);

        assertEquals(1, chapters.size());
        assertEquals("第三章", chapters.get(0).name());
        assertEquals(List.of("3-1 引言", "3-2 换路定则", "3-7 一阶电路的三要素法"),
                chapters.get(0).documents().stream()
                        .map(d -> d.relPath().substring(d.relPath().lastIndexOf('/') + 1)
                                .replaceAll("\\.[^.]+$", ""))
                        .toList());
        assertEquals(3, chapters.get(0).chunks().size());
    }

    @Test
    void usesChapterTitleDocumentForSectionGroup() {
        List<DocumentRow> docs = List.of(
                doc("d1", "电路/3-1 引言.pdf"),
                doc("d2", "电路/第三章 动态电路的时域分析.docx")
        );
        List<ChunkRow> chunks = List.of(chunk("c1", "d1"), chunk("c2", "d2"));

        List<KnowledgeMap.Chapter> chapters = KnowledgeMap.build(docs, chunks);

        assertEquals(1, chapters.size());
        assertEquals("第三章 动态电路的时域分析", chapters.get(0).name());
        assertEquals(2, chapters.get(0).documents().size());
    }

    private static DocumentRow doc(String id, String path) {
        return new DocumentRow(id, "course", path, "ppt", "LECTURE", 1, 100, 90, 0, "", "OK", 63, 0, 0);
    }

    private static ChunkRow chunk(String id, String docId) {
        return new ChunkRow(id, docId, "course", 0, 1, 1, "SLIDE", "h", "text", 10, "summary", "必会");
    }
}