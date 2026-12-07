package com.examhelper.write;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.model.DomainEnums.BankCategory;
import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.Course;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.PracticeRequirement;
import com.examhelper.retrieve.CitationMap;
import com.examhelper.write.PromptBuilder.PracticeMaterial;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PromptBuilderTest {

    private final PromptBuilder builder = new PromptBuilder();
    private final Course course = new Course("c1", "概率论", "HARD", 0);

    @Test
    void formulaSectionedExampleIsPresentWithSingleBackslashLatex() {
        String system = PromptBuilder.FIXED_PREFIX;
        assertTrue(system.contains("<<<CONTENT>>>"));
        assertTrue(system.contains("<<<MEMORY>>>"));
        assertTrue(system.contains("<<<CITATIONS>>>"));
        assertTrue(system.contains("<<<PRACTICES>>>"));
        assertTrue(system.contains("\\(v=\\frac{dx}{dt}\\) [S1]"));
    }

    @Test
    void globalSkeletonIsByteIdenticalInCoursePrefixAcrossChapters() {
        ChunkRow c1 = chunk("k1", "第一章材料");
        ChunkRow c2 = chunk("k2", "第二章材料");
        Map<String, DocumentRow> docs = Map.of("d1", doc("d1"));
        String skeleton = "- 第一章：条件概率\n- 第二章：随机变量";

        PromptBuilder.Prompt first = builder.build(course, "整理提纲", "第一章", "standard",
                null, false, List.of(c1), docs, CitationMap.of(List.of(c1)), "", false,
                List.of(), "", skeleton);
        PromptBuilder.Prompt second = builder.build(course, "整理提纲", "第二章", "standard",
                null, false, List.of(c2), docs, CitationMap.of(List.of(c2)), "", false,
                List.of(), "", skeleton);

        assertEquals(first.coursePrefix(), second.coursePrefix());
        assertTrue(first.coursePrefix().contains("全课知识脉络"));
        assertTrue(first.coursePrefix().contains(skeleton));
        assertTrue(PromptBuilder.FIXED_PREFIX.contains("严禁"));
        assertTrue(PromptBuilder.FIXED_PREFIX.contains("承上启下"));
    }

    @Test
    void coursePrefixStaysByteIdenticalEvenWhenChapterPracticeCountDiffers() {
        ChunkRow c1 = chunk("k1", "第一章材料");
        ChunkRow c2 = chunk("k2", "第二章材料");
        Map<String, DocumentRow> docs = Map.of("d1", doc("d1"));

        PromptBuilder.Prompt first = builder.build(course, "整理提纲", "第一章", "standard",
                2, false, List.of(c1), docs, CitationMap.of(List.of(c1)), "", false);
        PromptBuilder.Prompt second = builder.build(course, "整理提纲", "第二章", "standard",
                5, false, List.of(c2), docs, CitationMap.of(List.of(c2)), "", false);

        assertEquals(first.coursePrefix(), second.coursePrefix());
        assertTrue(first.variableSuffix().contains("题目数量=2"));
        assertTrue(second.variableSuffix().contains("题目数量=5"));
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
        assertTrue(prompt.coursePrefix().contains("开卷查阅补充要求"));
    }

    @Test
    void depthGuidanceDifferentiatesBriefStandardAndDeep() {
        ChunkRow c1 = chunk("k1", "材料");
        Map<String, DocumentRow> docs = Map.of("d1", doc("d1"));
        CitationMap map = CitationMap.of(List.of(c1));

        String brief = builder.build(course, "提纲", "第一章", "brief", 0, false,
                List.of(c1), docs, map, "", false).coursePrefix();
        String standard = builder.build(course, "提纲", "第一章", "standard", 0, false,
                List.of(c1), docs, map, "", false).coursePrefix();
        String deep = builder.build(course, "提纲", "第一章", "deep", 0, false,
                List.of(c1), docs, map, "", false).coursePrefix();

        assertTrue(brief.contains("深度要求（速览"));
        assertTrue(brief.contains("800～1500"));
        assertTrue(standard.contains("深度要求（标准"));
        assertTrue(standard.contains("2000～3500"));
        assertTrue(deep.contains("深度要求（详解"));
        assertTrue(deep.contains("3500～5500"));
    }

    @Test
    void rendersChapterOutlineWithoutGrantingCitationSlotsAndPreserves2400Chars() {
        String longText = "A".repeat(2000) + "尾段关键步骤";
        ChunkRow c1 = chunk("k1", longText);
        Map<String, DocumentRow> docs = Map.of("d1", doc("d1"));
        PromptBuilder.Prompt prompt = builder.build(course, "提纲", "第一章", "standard",
                null, false, List.of(c1), docs, CitationMap.of(List.of(c1)), "", false,
                List.of(), "- 《a.pptx》第 5 张 [常考]：补充主题");

        assertTrue(prompt.variableSuffix().contains("尾段关键步骤"), "2400 字符内的文本不应被过早截断");
        assertTrue(prompt.variableSuffix().contains("本章其余页面索引清单"));
        assertTrue(prompt.variableSuffix().contains("- 《a.pptx》第 5 张 [常考]：补充主题"));
        assertTrue(prompt.variableSuffix().contains("严禁为其编造 [S] 槽位"));
    }

    @Test
    void distinguishesZeroPartialAndFullBankGuidanceWithoutChangingCoursePrefix() {
        ChunkRow c1 = chunk("k1", "第一章材料");
        ChunkRow c2 = chunk("k2", "第二章材料");
        Map<String, DocumentRow> docs = Map.of("d1", doc("d1"));
        PracticeMaterial p1 = new PracticeMaterial("P1", "u1", "f1", BankCategory.EXAM,
                "题干1", "答1", "解1", "exam.pdf", "PAGE", 1);
        PracticeMaterial p2 = new PracticeMaterial("P2", "u2", "f2", BankCategory.EXAM,
                "题干2", "答2", "解2", "exam.pdf", "PAGE", 2);

        PromptBuilder.Prompt zeroBank = builder.build(course, "提纲", "第一章", "standard",
                PracticeRequirement.exact(3), false, List.of(c1), docs, CitationMap.of(List.of(c1)),
                "", false, List.of(), "");
        PromptBuilder.Prompt partialBank = builder.build(course, "提纲", "第二章", "standard",
                PracticeRequirement.exact(3), false, List.of(c2), docs, CitationMap.of(List.of(c2)),
                "", false, List.of(p1), "");
        PromptBuilder.Prompt fullBank = builder.build(course, "提纲", "第二章", "standard",
                PracticeRequirement.exact(2), false, List.of(c2), docs, CitationMap.of(List.of(c2)),
                "", false, List.of(p1, p2), "");

        assertEquals(zeroBank.coursePrefix(), partialBank.coursePrefix());
        assertEquals(partialBank.coursePrefix(), fullBank.coursePrefix());
        assertTrue(zeroBank.variableSuffix().contains("未检索到匹配题库原题"));
        assertTrue(zeroBank.variableSuffix().contains("严禁输出 []"));
        assertTrue(partialBank.variableSuffix().contains("当前仅检索到 1 道题库候选"));
        assertTrue(partialBank.variableSuffix().contains("还差 2 道"));
        assertTrue(fullBank.variableSuffix().contains("优先从 P1..P2 中选取"));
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
