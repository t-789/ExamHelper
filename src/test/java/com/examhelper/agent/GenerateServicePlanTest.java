package com.examhelper.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.plan.PlanSpec;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class GenerateServicePlanTest {

    @Test
    void scalesMaxChunksByDepth() {
        assertEquals(4, GenerateService.maxChunksForDepth(8, "brief"));
        assertEquals(8, GenerateService.maxChunksForDepth(8, "standard"));
        assertEquals(16, GenerateService.maxChunksForDepth(8, "deep"));

        assertEquals(12, GenerateService.maxChunksForDepth(24, "brief"));
        assertEquals(24, GenerateService.maxChunksForDepth(24, "standard"));
        assertEquals(48, GenerateService.maxChunksForDepth(24, "deep"));
    }

    @Test
    void scalesBudgetWithoutSlashingLookupOrPass() {
        assertEquals(5500, GenerateService.budgetFor("HARD", "brief", 10000));
        assertEquals(10000, GenerateService.budgetFor("HARD", "standard", 10000));
        assertEquals(18000, GenerateService.budgetFor("HARD", "deep", 10000));

        assertEquals(10000, GenerateService.budgetFor("LOOKUP", "standard", 10000));
        assertEquals(18000, GenerateService.budgetFor("LOOKUP", "deep", 10000));
        assertEquals(8500, GenerateService.budgetFor("PASS", "standard", 10000));
    }

    @Test
    void detailScopeOnlyDeepensTargetChapters() {
        PlanSpec spec = new PlanSpec(Set.of(), Set.of(3, 4), "deep", 0, 0, false, "详细讲解第3、4章");
        assertEquals("deep", GenerateService.chapterDepth(spec, "第三章 真空中的静电场"));
        assertEquals("deep", GenerateService.chapterDepth(spec, "第四章 静电场中的导体"));
        assertEquals("standard", GenerateService.chapterDepth(spec, "第五章 真空中稳恒电流的磁场"));
    }

    @Test
    void noDetailScopeUsesGlobalDepth() {
        PlanSpec spec = new PlanSpec(Set.of(), Set.of(), "deep", 0, 0, false, "详细复习大纲");
        assertEquals("deep", GenerateService.chapterDepth(spec, "第一章 质点运动学"));
    }

    @Test
    void allocatesPracticeWithDetailFirst() {
        List<KnowledgeMap.Chapter> chapters = List.of(
                new KnowledgeMap.Chapter("第一章 质点运动学", List.of(), List.of()),
                new KnowledgeMap.Chapter("第二章 质点动力学", List.of(), List.of()),
                new KnowledgeMap.Chapter("第三章 真空中的静电场", List.of(), List.of()));
        PlanSpec total = new PlanSpec(Set.of(), Set.of(3), "deep", 5, 0, false, "配 5 道题");
        Map<String, Integer> allocated = GenerateService.allocatePractice(total, chapters);
        assertEquals(2, allocated.get("第三章 真空中的静电场"));
        assertEquals(2, allocated.get("第一章 质点运动学"));
        assertEquals(1, allocated.get("第二章 质点动力学"));

        PlanSpec perChapter = new PlanSpec(Set.of(), Set.of(), "standard", 0, 2, false, "每章 2 道题");
        assertEquals(2, GenerateService.allocatePractice(perChapter, chapters)
                .get("第二章 质点动力学"));

        PlanSpec none = new PlanSpec(Set.of(), Set.of(), "standard", 0, 0, false, "复习大纲");
        assertEquals(Map.of(), GenerateService.allocatePractice(none, chapters));
    }

    @Test
    void allocatesSmallPracticeEvenlyAcrossChaptersWhenNoDetail() {
        List<KnowledgeMap.Chapter> chapters = new ArrayList<>();
        for (int i = 1; i <= 11; i++) {
            chapters.add(new KnowledgeMap.Chapter("第" + i + "章", List.of(), List.of()));
        }
        PlanSpec spec = new PlanSpec(Set.of(), Set.of(), "standard", 5, 0, false, "配 5 道题");
        Map<String, Integer> allocated = GenerateService.allocatePractice(spec, chapters);
        assertEquals(5, allocated.values().stream().mapToInt(Integer::intValue).sum());
        // Should distribute into late chapters too, not all in first 5
        assertTrue(allocated.keySet().stream().anyMatch(name ->
                name.equals("第9章") || name.equals("第10章") || name.equals("第11章")),
                "少量题目应均匀覆盖后半部分章节：" + allocated);
    }

    @Test
    void buildsChapterOutlineWithinLimitAndWithoutCitationSlots() {
        DocumentRow doc = new DocumentRow("d1", "c1", "chap3/动态电路.pdf", "pdf", "LECTURE",
                120, 1000, 900, 0, "", "OK", 630, 0, 0);
        List<ChunkRow> all = new ArrayList<>();
        for (int i = 1; i <= 80; i++) {
            all.add(new ChunkRow("k" + i, "d1", "c1", i, i, i, "PAGE", "h",
                    "正文-" + i, 50, "电容与电感响应第" + i + "页核心结论 [S9]",
                    i % 3 == 0 ? "必会" : "了解"));
        }
        Map<String, List<String>> kps = new java.util.HashMap<>();
        for (int i = 1; i <= 80; i++) {
            kps.put("k" + i, List.of("储能公式", "VCR"));
        }
        String outline = GenerateService.buildChapterOutline(all, List.of("k1", "k2"),
                Map.of("d1", doc), kps);
        assertTrue(outline.length() <= 3200, "索引清单不得超过 3200 字符：" + outline.length());
        assertTrue(outline.contains("《动态电路.pdf》"), "应包含短文件名：" + outline);
        assertTrue(outline.contains("[必会]"), "抽样应优先保留必会页：" + outline);
        assertTrue(outline.contains("（关键词：储能公式、VCR）"), "应保留知识点关键词：" + outline);
        assertTrue(outline.contains("已按章节脉络抽样列出"));
        assertFalse(outline.contains("[S9]"), "索引清单中不得保留 [S] 槽位字样");
    }

    @Test
    void keepsAtLeastOneChunkForTinyBase() {
        assertEquals(1, GenerateService.maxChunksForDepth(1, "brief"));
        assertEquals(2, GenerateService.maxChunksForDepth(1, "deep"));
        assertEquals(1, GenerateService.maxChunksForDepth(0, "standard"));
    }
}
