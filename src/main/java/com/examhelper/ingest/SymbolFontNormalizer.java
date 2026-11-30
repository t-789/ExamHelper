package com.examhelper.ingest;

import org.apache.pdfbox.pdmodel.font.encoding.GlyphList;
import org.apache.pdfbox.pdmodel.font.encoding.SymbolEncoding;

/**
 * 清洗 PDF 抽取文本中的 Adobe Symbol / Wingdings 私用区字符（U+F000–U+F0FF、U+F8E5–U+F8FE）。
 * 优先复用 PDFBox 自带的 SymbolEncoding + Adobe Glyph List 还原标准 Unicode；
 * 无法映射的括号分段与 Wingdings 项目符号做保守清洗，避免私用区乱码入库或污染展示。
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
            if (isTargetPua(c)) {
                if (out == null) {
                    out = new StringBuilder(text.length());
                    out.append(text, 0, i);
                }
                String mapped = toUnicode(c);
                if (mapped.length() == 1 && isPrivateUse(mapped.charAt(0))) {
                    if (c >= 0xF8E5 && c <= 0xF8FE) {
                        out.append(' ');
                    } else if (isLineStart(text, i)) {
                        out.append("• ");
                        if (i + 1 < text.length() && (text.charAt(i + 1) == ' ' || text.charAt(i + 1) == '\t')) {
                            i++;
                        }
                    } else {
                        out.append(' ');
                    }
                } else {
                    out.append(mapped);
                }
            } else if (out != null) {
                out.append(c);
            }
        }
        return out == null ? text : out.toString();
    }

    private static boolean isTargetPua(char c) {
        return (c >= 0xF000 && c <= 0xF0FF) || (c >= 0xF8E5 && c <= 0xF8FE);
    }

    private static boolean isPrivateUse(char c) {
        return c >= 0xE000 && c <= 0xF8FF;
    }

    private static boolean isLineStart(String text, int index) {
        for (int j = index - 1; j >= 0; j--) {
            char ch = text.charAt(j);
            if (ch == '\n' || ch == '\r') {
                return true;
            }
            if (ch != ' ' && ch != '\t') {
                return false;
            }
        }
        return true;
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
        if (pua >= 0xF8E5 && pua <= 0xF8FE) {
            return String.valueOf(pua);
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
                    || (mapped >= 0xF8E5 && mapped <= 0xF8FE))) {
                return toUnicode(mapped, depth + 1);
            }
        }
        return unicode;
    }
}
