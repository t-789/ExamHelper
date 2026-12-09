package com.examhelper.write;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class MemoryCompressorTest {

    @Test
    void enforcesQuotas() {
        StringBuilder html = new StringBuilder();
        for (int i = 1; i <= 12; i++) {
            html.append("<h3>知识点").append(i).append("</h3>");
        }
        for (int i = 1; i <= 8; i++) {
            html.append("<p>公式 P(A)=x").append(i).append("</p>");
        }
        for (int i = 1; i <= 6; i++) {
            html.append("<p>易错点").append(i).append("</p>");
        }
        List<String> citations = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            citations.add("S" + i);
        }

        MemoryCompressor.SectionMemory memory = MemoryCompressor.compress(
                "第一章", html.toString(), "本章摘要", citations);

        assertTrue(memory.concepts().size() <= 8);
        assertTrue(memory.formulas().size() <= 6);
        assertTrue(memory.traps().size() <= 4);
        assertEquals(10, memory.citations().size(), "出处引用必须全量保留");
    }

    @Test
    void rendersWithinBudgetAndKeepsRecentChapters() {
        List<MemoryCompressor.SectionMemory> memories = List.of(
                new MemoryCompressor.SectionMemory("第一章", List.of("A", "B"), List.of(), List.of(),
                        List.of(), List.of("衔接一"), List.of("S1")),
                new MemoryCompressor.SectionMemory("第二章", List.of("C"), List.of("f(x)=1"), List.of(),
                        List.of(), List.of("衔接二"), List.of("S2"))
        );
        String rendered = MemoryCompressor.render(memories, 200);
        assertTrue(rendered.contains("第二章"));
        assertTrue(rendered.contains("f(x)=1"));
        assertTrue(rendered.length() <= 260);
    }

    @Test
    void fallsBackToMemoryWhenNoHeadings() {
        MemoryCompressor.SectionMemory memory = MemoryCompressor.compress(
                "第一章", "<p>没有小标题</p>", "本章讲了条件概率与独立性", List.of("S1"));
        assertEquals(1, memory.concepts().size());
        assertTrue(memory.concepts().get(0).contains("条件概率"));
    }

    @Test
    void keepsInlineTagsIntactDropsEmptyTrapLabelsAndDeduplicates() {
        String html = """
                <h2>第三章 多元随机变量</h2>
                <h3>联合分布</h3>
                <p>材料边界说明：本次没有提供第一章材料。</p>
                <ul>
                  <li><strong>公式</strong>：\\(F(x,y)=P\\{X\\le x, Y\\le y\\}\\)</li>
                  <li><strong>易错点</strong>：互斥不等于独立</li>
                  <li><strong>常见易错</strong></li>
                  <li><strong>易错点</strong></li>
                  <li><strong>易错点</strong>：互斥不等于独立</li>
                </ul>
                """;
        MemoryCompressor.SectionMemory memory = MemoryCompressor.compress(
                "第三章", html, "摘要", List.of("S1", "S2", "S1", "S2"));

        assertEquals(List.of("公式：\\(F(x,y)=P\\{X\\le x, Y\\le y\\}\\)"), memory.formulas());
        assertEquals(List.of("易错点：互斥不等于独立"), memory.traps());
        assertEquals(List.of("S1", "S2"), memory.citations());
    }

    @Test
    void preservesMultilineMathDecodesEntitiesAndAvoidsCuttingInsideFormula() {
        String html = """
                <h3>分布函数 &amp; 性质</h3>
                <div class="math-block">\\[
                E(X)=\\sum_k x_k p_k
                \\]</div>
                <p>区间概率：\\(P(a&lt;X\\le b)=F(b)-F(a)\\)</p>
                <p>电阻串联：\\(R=\\sum R_k\\)，分压 \\(u_k=\\frac{R_k}{R}U\\)；两电阻分压 \\(u_1=\\frac{R_1}{R_1+R_2}U\\)，总电阻增大。</p>
                <p>注意：\\(q_1q_2<0\\) 时相吸，\\(r<R\\) 时球内场强为零。</p>
                """;
        MemoryCompressor.SectionMemory memory = MemoryCompressor.compress(
                "第二章", html, "掌握公式 \\(F(x)=P(X\\le x)\\) 及性质。", List.of("S1"));

        assertEquals(List.of("分布函数 & 性质"), memory.concepts());
        assertEquals(3, memory.formulas().size(), "应提取多行块级公式、实体公式与长行公式：" + memory.formulas());
        assertEquals("\\[ E(X)=\\sum_k x_k p_k \\]", memory.formulas().get(0));
        assertEquals("区间概率：\\(P(a<X\\le b)=F(b)-F(a)\\)", memory.formulas().get(1));
        String longFormula = memory.formulas().get(2);
        assertTrue(longFormula.contains("\\(u_1=\\frac{R_1}{R_1+R_2}U\\)"),
                "不得从公式中间截断：" + longFormula);
        assertEquals(-1, MemoryCompressor.findUnclosedMathStart(longFormula), "公式定界符必须完整闭合：" + longFormula);
        assertEquals(List.of("注意：\\(q_1q_2<0\\) 时相吸，\\(r<R\\) 时球内场强为零。"), memory.traps());
    }

    @Test
    void repairsCorruptedHistoricalMemoryFromSectionHtmlWhileKeepingCarryForward() {
        String html = """
                <h3>1. 电阻串联与分压</h3>
                <div class="math-block">\\[
                E(X)=\\sum_k x_k p_k
                \\]</div>
                <p>电阻串联：\\(R=\\sum R_k\\)，分压 \\(u_k=\\frac{R_k}{R}U\\)；两电阻分压 \\(u_1=\\frac{R_1}{R_1+R_2}U\\)。</p>
                <p>区间概率：\\(P(a&lt;X\\le b)=F(b)-F(a)\\)</p>
                """;
        MemoryCompressor.SectionMemory corrupted = new MemoryCompressor.SectionMemory(
                "第二章",
                List.of("1. 电阻串联与分压"),
                List.of("E(X)=\\sum_k x_k p_k", "电阻串联：\\(R=\\sum R_k\\)，两电阻分压 \\(u_1=\\f…", "P(a&lt;X\\le b)=F(b)-F(a)"),
                List.of(),
                List.of(),
                List.of("保留原有跨章衔接，含公式 \\(R=\\sum R_k\\) 及半截尾巴 \\(u_1=\\f…"),
                List.of("S1", "S2")
        );

        String repairedJson = MemoryCompressor.repairDisplayMemory("第二章", html, corrupted.toJson());
        MemoryCompressor.SectionMemory repaired = com.examhelper.util.Json.read(
                repairedJson, MemoryCompressor.SectionMemory.class);

        assertEquals(List.of("S1", "S2"), repaired.citations());
        assertEquals(3, repaired.formulas().size());
        assertEquals("\\[ E(X)=\\sum_k x_k p_k \\]", repaired.formulas().get(0));
        assertTrue(repaired.formulas().get(1).contains("\\(u_1=\\frac{R_1}{R_1+R_2}U\\)"));
        assertEquals("区间概率：\\(P(a<X\\le b)=F(b)-F(a)\\)", repaired.formulas().get(2));
        for (String formula : repaired.formulas()) {
            assertEquals(-1, MemoryCompressor.findUnclosedMathStart(formula), "修复后不得残留未闭合公式：" + formula);
        }
        assertEquals(List.of("保留原有跨章衔接，含公式 \\(R=\\sum R_k\\) 及半截尾巴…"), repaired.carryForward());

        // 正常摘要原样透传不改写
        String cleanJson = new MemoryCompressor.SectionMemory(
                "第一章", List.of("概念"), List.of("公式 \\(E=mc^2\\)"), List.of(), List.of(),
                List.of("衔接"), List.of("S1")).toJson();
        assertEquals(cleanJson, MemoryCompressor.repairDisplayMemory("第一章", html, cleanJson));
    }
}