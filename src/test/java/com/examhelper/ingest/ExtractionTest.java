package com.examhelper.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.ingest.TextExtractor.PageText;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 用自造文档验证三种解析器，避免依赖外部样例资料。 */
class ExtractionTest {

    @TempDir
    Path dir;

    @Test
    void extractsPptxSlides() throws Exception {
        Path file = dir.resolve("chapter1.pptx");
        try (XMLSlideShow ppt = new XMLSlideShow()) {
            XSLFSlide slide1 = ppt.createSlide();
            slide1.createTextBox().setText("Chapter 1 Probability Basics");
            XSLFSlide slide2 = ppt.createSlide();
            slide2.createTextBox().setText("Definition: sample space");
            try (var out = Files.newOutputStream(file)) {
                ppt.write(out);
            }
        }
        List<PageText> pages = TextExtractor.extract(file, "pptx");
        assertEquals(2, pages.size());
        assertTrue(pages.get(0).text().contains("Probability Basics"));
        assertTrue(pages.get(1).text().contains("sample space"));
    }

    @Test
    void extractsDocxParagraphsAndTables() throws Exception {
        Path file = dir.resolve("homework.docx");
        try (XWPFDocument doc = new XWPFDocument()) {
            doc.createParagraph().createRun().setText("Homework 1: Bayes theorem");
            XWPFTable table = doc.createTable(1, 2);
            table.getRow(0).getCell(0).setText("P(A|B)");
            table.getRow(0).getCell(1).setText("conditional probability");
            try (var out = Files.newOutputStream(file)) {
                doc.write(out);
            }
        }
        List<PageText> pages = TextExtractor.extract(file, "docx");
        assertTrue(pages.size() >= 2, "段落与表格分别作为可溯源位置");
        String all = pages.stream().map(PageText::text).reduce("", (a, b) -> a + "\n" + b);
        assertTrue(all.contains("Bayes theorem"));
        assertTrue(all.contains("conditional probability"));
        assertEquals(1, pages.get(0).no());
        assertTrue(pages.get(1).no() > pages.get(0).no());
    }

    @Test
    void extractsPdfPageByPage() throws Exception {
        Path file = dir.resolve("notes.pdf");
        try (PDDocument doc = new PDDocument()) {
            for (int i = 1; i <= 2; i++) {
                PDPage page = new PDPage(PDRectangle.A4);
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    cs.beginText();
                    cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    cs.newLineAtOffset(50, 700);
                    cs.showText("Page " + i + " random variable distribution");
                    cs.endText();
                }
            }
            doc.save(file.toFile());
        }
        List<PageText> pages = TextExtractor.extract(file, "pdf");
        assertEquals(2, pages.size());
        assertTrue(pages.get(0).text().contains("Page 1"));
        assertTrue(pages.get(1).text().contains("Page 2"));
    }

    @Test
    void rejectsUnknownExtension() {
        assertTrue(TextExtractor.supported("pptx"));
        assertTrue(TextExtractor.supported("PDF"));
        assertTrue(!TextExtractor.supported("java"));
        assertTrue(!TextExtractor.supported("exe"));
    }
}