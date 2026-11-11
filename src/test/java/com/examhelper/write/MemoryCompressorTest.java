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
}