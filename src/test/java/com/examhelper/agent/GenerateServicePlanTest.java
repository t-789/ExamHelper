package com.examhelper.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.examhelper.plan.PlanSpec;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class GenerateServicePlanTest {

    @Test
    void scalesMaxChunksByDepth() {
        assertEquals(4, GenerateService.maxChunksForDepth(8, "brief"));
        assertEquals(8, GenerateService.maxChunksForDepth(8, "standard"));
        assertEquals(24, GenerateService.maxChunksForDepth(8, "deep"));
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
    void keepsAtLeastOneChunkForTinyBase() {
        assertEquals(1, GenerateService.maxChunksForDepth(1, "brief"));
        assertEquals(3, GenerateService.maxChunksForDepth(1, "deep"));
        assertEquals(1, GenerateService.maxChunksForDepth(0, "standard"));
    }
}