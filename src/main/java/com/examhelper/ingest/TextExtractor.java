package com.examhelper.ingest;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.hwpf.HWPFDocument;
import org.apache.poi.hwpf.extractor.WordExtractor;
import org.apache.poi.sl.usermodel.GroupShape;
import org.apache.poi.sl.usermodel.Shape;
import org.apache.poi.sl.usermodel.Slide;
import org.apache.poi.sl.usermodel.SlideShow;
import org.apache.poi.sl.usermodel.SlideShowFactory;
import org.apache.poi.sl.usermodel.TableShape;
import org.apache.poi.sl.usermodel.TextShape;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;

/**
 * 文本抽取：PDF 按页、PPT/PPTX 按张、DOCX/DOC 整篇。
 * 只做抽取，不做清洗（清洗见 {@link Cleaner}）。
 */
public final class TextExtractor {

    public record PageText(int no, String text) {
    }

    private TextExtractor() {
    }

    public static List<PageText> extract(Path file, String ext) throws IOException {
        return switch (ext.toLowerCase(Locale.ROOT)) {
            case "pdf" -> pdf(file);
            case "ppt", "pptx" -> slides(file);
            case "docx" -> docx(file);
            case "doc" -> doc(file);
            default -> throw new IOException("不支持的扩展名: " + ext);
        };
    }

    private static List<PageText> pdf(Path file) throws IOException {
        List<PageText> pages = new ArrayList<>();
        try (PDDocument doc = Loader.loadPDF(file.toFile())) {
            int total = doc.getNumberOfPages();
            for (int i = 1; i <= total; i++) {
                PDFTextStripper stripper = new PDFTextStripper();
                stripper.setStartPage(i);
                stripper.setEndPage(i);
                stripper.setSortByPosition(true);
                String text;
                try {
                    text = stripper.getText(doc);
                } catch (Exception e) {
                    text = "";
                }
                pages.add(new PageText(i, text));
            }
        }
        return pages;
    }

    private static List<PageText> slides(Path file) throws IOException {
        List<PageText> pages = new ArrayList<>();
        try (SlideShow<?, ?> show = SlideShowFactory.create(file.toFile(), null, true)) {
            int index = 1;
            for (Slide<?, ?> slide : show.getSlides()) {
                StringBuilder sb = new StringBuilder();
                collectShapes(slide.getShapes(), sb);
                pages.add(new PageText(index++, sb.toString()));
            }
        }
        return pages;
    }

    @SuppressWarnings("unchecked")
    private static void collectShapes(Iterable<? extends Shape<?, ?>> shapes, StringBuilder sb) {
        for (Shape<?, ?> shape : shapes) {
            if (shape instanceof TableShape<?, ?> table) {
                for (int r = 0; r < table.getNumberOfRows(); r++) {
                    for (int c = 0; c < table.getNumberOfColumns(); c++) {
                        org.apache.poi.sl.usermodel.TableCell<?, ?> cell = table.getCell(r, c);
                        if (cell != null) {
                            appendText(cell.getText(), sb);
                        }
                    }
                }
            } else if (shape instanceof TextShape<?, ?> text) {
                appendText(text.getText(), sb);
            } else if (shape instanceof GroupShape<?, ?> group) {
                collectShapes(group.getShapes(), sb);
            }
        }
    }

    private static void appendText(String text, StringBuilder sb) {
        if (text == null) {
            return;
        }
        String cleaned = text.replace('\u000b', '\n').replace('\r', '\n');
        if (!cleaned.isBlank()) {
            sb.append(cleaned.strip()).append('\n');
        }
    }

    /** Word 无法可靠分页：每个非空段落作为一个可溯源位置（段落号）。 */
    private static List<PageText> docx(Path file) throws IOException {
        List<PageText> paragraphs = new ArrayList<>();
        int no = 0;
        try (XWPFDocument doc = new XWPFDocument(java.nio.file.Files.newInputStream(file))) {
            for (XWPFParagraph p : doc.getParagraphs()) {
                String text = p.getText();
                if (text != null && !text.isBlank()) {
                    paragraphs.add(new PageText(++no, text));
                }
            }
            for (XWPFTable table : doc.getTables()) {
                StringBuilder sb = new StringBuilder();
                for (XWPFTableRow row : table.getRows()) {
                    for (XWPFTableCell cell : row.getTableCells()) {
                        sb.append(cell.getText()).append('\t');
                    }
                    sb.append('\n');
                }
                if (!sb.toString().isBlank()) {
                    paragraphs.add(new PageText(++no, sb.toString().strip()));
                }
            }
        }
        if (paragraphs.isEmpty()) {
            paragraphs.add(new PageText(1, ""));
        }
        return paragraphs;
    }

    private static List<PageText> doc(Path file) throws IOException {
        List<PageText> paragraphs = new ArrayList<>();
        int no = 0;
        try (HWPFDocument doc = new HWPFDocument(java.nio.file.Files.newInputStream(file));
             WordExtractor extractor = new WordExtractor(doc)) {
            for (String text : extractor.getParagraphText()) {
                if (text != null && !text.isBlank()) {
                    paragraphs.add(new PageText(++no, text));
                }
            }
        }
        if (paragraphs.isEmpty()) {
            paragraphs.add(new PageText(1, ""));
        }
        return paragraphs;
    }

    public static boolean supported(String ext) {
        return switch (ext.toLowerCase(Locale.ROOT)) {
            case "pdf", "ppt", "pptx", "doc", "docx" -> true;
            default -> false;
        };
    }

    public static String extension(File file) {
        String name = file.getName();
        int i = name.lastIndexOf('.');
        return i < 0 ? "" : name.substring(i + 1).toLowerCase(Locale.ROOT);
    }
}