package com.examhelper.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class SymbolFontNormalizerTest {

    @Test
    void convertsAdobeSymbolPrivateUseToUnicode() {
        assertEquals("ρ ω θ ∈ ≤ ≥ ∫ ⇔",
                SymbolFontNormalizer.normalize("\uF072 \uF077 \uF071 \uF0CE \uF0A3 \uF0B3 \uF0F2 \uF0DB"));
        assertEquals("∀x ∈ \u2126, x ⋅ y × z",
                SymbolFontNormalizer.normalize("\uF022x \uF0CE \uF057, x \uF0D7 y \uF0B4 z"));
        assertEquals("∂Φ \u2206Σ",
                SymbolFontNormalizer.normalize("\uF0B6\uF046 \uF044\uF053"));
        assertEquals("⎧⎨⎩⎪",
                SymbolFontNormalizer.normalize("\uF8F1\uF8F2\uF8F3\uF8F4"));
        assertEquals("⎧⎨⎩⎪",
                SymbolFontNormalizer.normalize("\uF0EC\uF0ED\uF0EE\uF0EF"));
    }

    @Test
    void normalizesUnmappedWingdingsBulletsAndBracketPieces() {
        assertEquals("• 列表项一\n  • 列表项二",
                SymbolFontNormalizer.normalize("\uF097 列表项一\n  \uF07F 列表项二"));
        assertEquals("a b", SymbolFontNormalizer.normalize("a\uF8EBb"));
        assertEquals("x y", SymbolFontNormalizer.normalize("x\uF000y"));
        assertEquals("普通文本 ABC 123", SymbolFontNormalizer.normalize("普通文本 ABC 123"));
        assertEquals("", SymbolFontNormalizer.normalize(null));
    }
}
