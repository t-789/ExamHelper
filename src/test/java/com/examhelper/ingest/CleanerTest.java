package com.examhelper.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.ingest.TextExtractor.PageText;
import java.util.List;
import org.junit.jupiter.api.Test;

class CleanerTest {

    @Test
    void removesHeadersNumericNoiseAndNearDuplicates() {
        String body = "定义：概率是随机事件发生可能性的度量，记作 P(A)，取值在 0 与 1 之间，"
                + "并且满足非负性与规范性这两条基本性质。";
        List<PageText> pages = List.of(
                new PageText(1, "课程页眉\n1 2 3 4\n" + body),
                new PageText(2, "课程页眉\n" + body),
                new PageText(3, "课程页眉\n" + body),
                new PageText(4, "课程页眉\n定理：若 A 与 B 互斥，则 P(A∪B)=P(A)+P(B)，这是加法公式。")
        );

        Cleaner.Result result = Cleaner.clean(pages);

        assertTrue(result.rawChars() > result.cleanChars());
        assertTrue(result.headerFooterLines() >= 3, "页眉应被识别");
        assertTrue(result.duplicatePages() >= 1, "近似重复页应被去除");
        String page1 = result.pages().get(0).text();
        assertTrue(!page1.contains("课程页眉"));
        assertTrue(!page1.contains("1 2 3 4"));
        assertTrue(page1.contains("概率是随机事件"));
    }

    @Test
    void keepsShortPagesAsLowText() {
        List<PageText> pages = List.of(
                new PageText(1, ""),
                new PageText(2, "图 1"),
                new PageText(3, "   ")
        );
        Cleaner.Result result = Cleaner.clean(pages);
        assertEquals(3, result.lowTextPages());
        assertTrue(result.cleanChars() < 10);
    }

    @Test
    void dropsTableOfContentsPage() {
        String toc = "目录\n第一章 概率论 ........ 1\n第二章 随机变量 ........ 12\n第三章 数字特征 ........ 30";
        Cleaner.Result result = Cleaner.clean(List.of(new PageText(1, toc)));
        assertEquals(0, result.cleanChars());
    }

    @Test
    void removesPageNumberVariants() {
        String body = "定义：条件概率 P(A|B)=P(AB)/P(B)，要求 P(B)>0，这是本章的核心公式。";
        List<PageText> pages = List.of(
                new PageText(1, "第 1 页 共 20 页\n" + body),
                new PageText(2, "3/20\n" + body + "（续）"),
                new PageText(3, "Page 4 of 20\n" + body + "（再续）")
        );
        Cleaner.Result result = Cleaner.clean(pages);
        String all = result.pages().stream().map(PageText::text).reduce("", (a, b) -> a + "\n" + b);
        assertTrue(!all.contains("第 1 页 共 20 页"));
        assertTrue(!all.contains("3/20"));
        assertTrue(!all.toLowerCase().contains("page 4 of 20"));
    }

    @Test
    void countsBlankPagesAsLowText() {
        List<PageText> pages = List.of(
                new PageText(1, "空白页"),
                new PageText(2, "\n\n"),
                new PageText(3, " ")
        );
        Cleaner.Result result = Cleaner.clean(pages);
        assertEquals(3, result.lowTextPages());
    }

    @Test
    void paragraphRatioDoesNotMarkDocxAsScannedPages() {
        assertFalse(IngestService.hasLowTextPageRatio("docx", 267, 229));
        assertFalse(IngestService.hasLowTextPageRatio("doc", 254, 175));
        assertTrue(IngestService.hasLowTextPageRatio("pdf", 100, 90));
        assertTrue(IngestService.hasLowTextPageRatio("pptx", 20, 16));
        assertFalse(IngestService.hasLowTextPageRatio("pdf", 9, 9));
    }
}