package com.examhelper.write;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.Course;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.retrieve.CitationMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PromptBuilderTest {

    private final PromptBuilder builder = new PromptBuilder();
    private final Course course = new Course("c1", "概率论", "HARD", 0);

    @Test
    void formulaJsonExampleParsesWithLatexBackslashesIntact() throws Exception {
        String system = PromptBuilder.FIXED_PREFIX;
        String example = system.split("合法完整示例：", 2)[1].split("。", 2)[0];
        var node = com.examhelper.util.Json.MAPPER.readTree(example);
        assertEquals("<h2>运动学</h2><p>\\(v=\\frac{dx}{dt}\\) [S1]</p>",
                node.path("html").asText());
        assertTrue(node.path("practices").isArray());
    }

    @Test
    void fixedPrefixIsByteIdenticalAcrossChapters() {
        ChunkRow c1 = chunk("k1", "第一章材料：条件概率定义");
        ChunkRow c2 = chunk("k2", "第二章材料：随机变量分布");
        Map<String, DocumentRow> docs = Map.of("d1", doc("d1"));

        PromptBuilder.Prompt first = builder.build(course, "整理提纲", "第一章", "standard",
                1, false, List.of(c1), docs, CitationMap.of(List.of(c1)), "", false);
        PromptBuilder.Prompt second = builder.build(course, "整理提纲", "第二章", "standard",
                1, false, List.of(c2), docs, CitationMap.of(List.of(c2)), "", false);

        assertEquals(first.system(), second.system());
        assertEquals(first.coursePrefix(), second.coursePrefix());
        assertTrue(first.variableSuffix().contains("条件概率"));
        assertFalse(first.variableSuffix().contains("随机变量分布"));
    }

    @Test
    void variableSuffixContainsOnlyCurrentChapterMaterial() {
        ChunkRow c1 = chunk("k1", "第一章材料");
        ChunkRow c2 = chunk("k2", "第二章材料");
        Map<String, DocumentRow> docs = Map.of("d1", doc("d1"));
        PromptBuilder.Prompt prompt = builder.build(course, "整理第二章", "第二章", "standard",
                0, false, List.of(c2), docs, CitationMap.of(List.of(c2)),
                "- 第一章：概念=条件概率；公式=P(A|B)=P(AB)/P(B)", false);
        assertTrue(prompt.variableSuffix().contains("第二章材料"));
        assertFalse(prompt.variableSuffix().contains("第一章材料"));
        assertTrue(prompt.variableSuffix().contains("跨章") || prompt.variableSuffix().contains("记忆"));
    }

    @Test
    void lookupCourseAddsNoPracticeHint() {
        ChunkRow c1 = chunk("k1", "材料");
        PromptBuilder.Prompt prompt = builder.build(
                new Course("c2", "计组", "LOOKUP", 0), "查定义", "第一章", "standard",
                0, false, List.of(c1), Map.of("d1", doc("d1")),
                CitationMap.of(List.of(c1)), "", true);
        assertTrue(prompt.user().contains("不要生成练习题"));
    }

    private static ChunkRow chunk(String id, String text) {
        return new ChunkRow(id, "d1", "c1", 0, 1, 1, "SLIDE", "h",
                text, 10, "summary", "必会");
    }

    private static DocumentRow doc(String id) {
        return new DocumentRow(id, "c1", "chap1/a.pptx", "pptx", "LECTURE",
                1, 100, 90, 0, "", "OK", 63, 0, 0);
    }
}
