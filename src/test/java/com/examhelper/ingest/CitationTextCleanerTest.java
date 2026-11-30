package com.examhelper.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class CitationTextCleanerTest {

    @Test
    void cleansSvmReplacementCharsAndMarksFormulaGap() {
        String raw = """
                核函数与非线性支持向量机
                \uFFFD \uFFFD \uFFFD \uFFFD = \uFFFD , \uFFFD
                \uFFFD \uFFFD \uFFFD ≤ \uFFFD \uFFFD
                如果函数  ,  = \uFFFD ∙ \uFFFD ，则称其为核函数。
                """;
        CitationTextCleaner.Cleaned cleaned = CitationTextCleaner.formatForDisplay(raw);
        assertTrue(cleaned.hasFormulaGap());
        assertFalse(cleaned.text().contains("\uFFFD"), "不应残留 U+FFFD：\n" + cleaned.text());
        assertTrue(cleaned.text().contains("核函数与非线性支持向量机"));
        assertTrue(cleaned.text().contains("[此处含公式/符号排版，详见原课件该页]"));
        assertTrue(cleaned.text().contains("[公式]"));
        // 连续两行乱码只保留一条占位标记
        assertEquals(1, cleaned.text().split("\\[此处含公式/符号排版，详见原课件该页\\]", -1).length - 1);
    }

    @Test
    void normalizesFakeLetterAndWingdingsBulletsWithoutTouchingPhysicsEquations() {
        String raw = """
                决策树与初识人工智能
                q 信息熵衡量样本集合纯度
                l 信息增益用于选择最优划分属性
                \uF097 剪枝可防止过拟合
                p = mv
                """;
        CitationTextCleaner.Cleaned cleaned = CitationTextCleaner.formatForDisplay(raw);
        assertFalse(cleaned.hasFormulaGap());
        assertTrue(cleaned.text().contains("• 信息熵衡量样本集合纯度"));
        assertTrue(cleaned.text().contains("• 信息增益用于选择最优划分属性"));
        assertTrue(cleaned.text().contains("• 剪枝可防止过拟合"));
        assertTrue(cleaned.text().contains("p = mv"), "普通物理公式 p = mv 不得被误改为列表符");
    }

    @Test
    void cleansSingleSlitDiffractionSegmentedBrackets() {
        String raw = """
                夫琅禾费单缝衍射暗纹条件
                \u239B \u239C \u239D
                \uF8F1 \uF8F2 \uF8F3
                a sin θ = ±kλ (k = 1, 2, 3)
                """;
        CitationTextCleaner.Cleaned cleaned = CitationTextCleaner.formatForDisplay(raw);
        assertTrue(cleaned.hasFormulaGap());
        assertFalse(cleaned.text().contains("\u239B"));
        assertFalse(cleaned.text().contains("\uF8F1"));
        assertTrue(cleaned.text().contains("a sin θ = ±kλ"));
    }

    @Test
    void joinsChineseHardLineBreaksAndDropsIsolatedCircuitDiagramLabels() {
        String raw = """
                电路的基本概念与基尔霍夫定律
                电路由电源、负载和中间环节三部分组成，
                用于实现电能的传输与信号的
                处理。
                S
                i
                L
                R
                基尔霍夫电流定律指出任一节点电流代数和为零。
                """;
        CitationTextCleaner.Cleaned cleaned = CitationTextCleaner.formatForDisplay(raw);
        assertFalse(cleaned.hasFormulaGap());
        assertTrue(cleaned.text().contains("电路由电源、负载和中间环节三部分组成，用于实现电能的传输与信号的处理。"),
                "中文硬折行应自然合并：\n" + cleaned.text());
        assertFalse(cleaned.text().contains("\nS\n"));
        assertFalse(cleaned.text().contains("\nL\n"));
        assertTrue(cleaned.text().contains("基尔霍夫电流定律指出任一节点电流代数和为零。"));
    }
}
