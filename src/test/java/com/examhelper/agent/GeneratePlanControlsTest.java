package com.examhelper.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.model.DomainEnums.PracticeMode;
import com.examhelper.plan.PlanControls;
import com.examhelper.plan.PlanSpec;
import com.examhelper.plan.ScopeParser;
import com.examhelper.web.ApiException;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class GeneratePlanControlsTest {

    @Test
    void controlsOverrideChaptersDepthAndPractice() {
        PlanSpec base = ScopeParser.parse("重点讲第 3 章和第 5 章，配 9 道题", 6, "standard");

        PlanSpec merged = GenerateService.mergeSpec(base,
                new PlanControls(Set.of(3), "brief", 5));

        assertEquals(Set.of(3), merged.chapterIndexes());
        assertEquals("brief", merged.depth());
        assertEquals(5, merged.practiceTotal());
        assertEquals(PracticeMode.EXACT, merged.practiceMode());
        assertEquals(5L, merged.practiceMinimum());
        assertFalse(merged.practicePerChapterScope());
    }

    @Test
    void zeroPracticeDisablesPracticeEvenWhenRequestAsks() {
        PlanSpec base = ScopeParser.parse("配 9 道题", 6, "standard");

        PlanSpec merged = GenerateService.mergeSpec(base, new PlanControls(null, null, 0));

        assertFalse(merged.needPractice());
        assertEquals(PracticeMode.NONE, merged.practiceMode());
        assertEquals(0, merged.practiceTotal());
    }

    @Test
    void rejectsUnknownDepthAndNegativePractice() {
        PlanSpec base = ScopeParser.parse("", 6, "standard");

        assertThrows(ApiException.class,
                () -> GenerateService.mergeSpec(base, new PlanControls(null, "extreme", null)));
        assertThrows(ApiException.class,
                () -> GenerateService.mergeSpec(base, new PlanControls(null, null, -1)));
    }

    @Test
    void controlDepthOverridesNaturalLanguageDetail() {
        PlanSpec base = ScopeParser.parse("重点讲第三章", 6, "standard");
        assertEquals("deep", GenerateService.chapterDepth(base, "第三章"));

        PlanSpec merged = GenerateService.mergeSpec(base, new PlanControls(Set.of(3), "brief", null));

        assertEquals("brief", GenerateService.chapterDepth(merged, "第三章"),
                "控件深度必须覆盖自然语言的逐章 detail");
        assertTrue(merged.detailIndexes().isEmpty());
    }

    @Test
    void controlPracticeOverridesFormulaOnly() {
        PlanSpec base = ScopeParser.parse("整理公式表", 6, "standard");
        assertTrue(base.formulaOnly());

        PlanSpec merged = GenerateService.mergeSpec(base,
                new PlanControls(Set.of(3), "standard", 5));

        assertFalse(merged.formulaOnly(), "确认题量后不得再静默只整理公式");
        assertEquals(5, merged.practiceTotal());
        assertEquals(PracticeMode.EXACT, merged.practiceMode());
    }

    @Test
    void effectiveRequestStatesConfirmedScopeAndPractice() {
        PlanSpec spec = GenerateService.mergeSpec(ScopeParser.parse("", 6, "standard"),
                new PlanControls(Set.of(3), "standard", 5));

        String request = GenerateService.effectiveRequest(spec, List.of("第三章 动态电路"),
                "多讲三要素法");

        assertTrue(request.contains("本次只生成以下章节：第三章 动态电路"));
        assertTrue(request.contains("练习题总题量：5"));
        assertTrue(request.contains("内容偏好（不得改变上述范围与题量）：多讲三要素法"));
    }
}