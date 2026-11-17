package com.examhelper.ingest;

import org.apache.pdfbox.pdmodel.font.encoding.GlyphList;
import org.apache.pdfbox.pdmodel.font.encoding.SymbolEncoding;

/**
 * 清洗 PDF 抽取文本中的 Adobe Symbol 字体私用区字符（U+F000–U+F0FF）。
 * 这些字符是 PDFBox 在缺少 ToUnicode 映射时对 Symbol 字体的兜底编码，
 * 直接复用 PDFBox 自带的 SymbolEncoding + Adobe Glyph List 还原为标准 Unicode，
 * 不手写映射表，避免希腊字母/数学符号被误改。
 */
public final class SymbolFontNormalizer {

    private SymbolFontNormalizer() {
    }

    public static String normalize(String text) {
        if (text == null || text.isEmpty()) {
            return text == null ? "" : text;
        }
        StringBuilder out = null;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c >= 0xF000 && c <= 0xF0FF) || (c >= 0xF8F1 && c <= 0xF8F4)) {
                if (out == null) {
                    out = new StringBuilder(text.length());
                    out.append(text, 0, i);
                }
                out.append(toUnicode(c));
            } else if (out != null) {
                out.append(c);
            }
        }
        return out == null ? text : out.toString();
    }

    static String toUnicode(char pua) {
        return toUnicode(pua, 0);
    }

    private static String toUnicode(char pua, int depth) {
        // F8F1–F8F4 是 Symbol 大括号分段，PDFBox SymbolEncoding 不覆盖，按实测语义映射。
        switch (pua) {
            case 0xF8F1:
                return "\u23A7";
            case 0xF8F2:
                return "\u23A8";
            case 0xF8F3:
                return "\u23A9";
            case 0xF8F4:
                return "\u23AA";
            default:
                break;
        }
        String name = SymbolEncoding.INSTANCE.getName(pua & 0xFF);
        if (name == null) {
            return String.valueOf(pua);
        }
        String unicode = GlyphList.getAdobeGlyphList().toUnicode(name);
        if (unicode == null || unicode.isEmpty()) {
            return String.valueOf(pua);
        }
        // AGL 对部分括号/装饰字符仍返回私用区码位，需二次归一，避免清洗后仍乱码。
        if (depth < 2 && unicode.length() == 1) {
            char mapped = unicode.charAt(0);
            if (mapped != pua && ((mapped >= 0xF000 && mapped <= 0xF0FF)
                    || (mapped >= 0xF8F1 && mapped <= 0xF8F4))) {
                return toUnicode(mapped, depth + 1);
            }
        }
        return unicode;
    }
}