package com.examhelper.plan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.model.DomainEnums.PracticeMode;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ScopeParserTest {

    @Test
    void parsesChapterNumberAndName() {
        PlanSpec spec = ScopeParser.parse("只复习第三章", 8, "standard");
        assertEquals(Set.of(3), spec.chapterIndexes());
        assertFalse(spec.allChapters());
    }

    @Test
    void parsesMultipleChapters() {
        PlanSpec spec = ScopeParser.parse("重点复习第 1、3 章", 8, "standard");
        assertEquals(Set.of(1, 3), spec.chapterIndexes());
    }

    @Test
    void parsesFirstNChapters() {
        PlanSpec spec = ScopeParser.parse("整理前两章的重点", 8, "standard");
        assertEquals(Set.of(1, 2), spec.chapterIndexes());
    }

    @Test
    void parsesRange() {
        PlanSpec spec = ScopeParser.parse("第一章到第三章", 8, "standard");
        assertEquals(Set.of(1, 2, 3), spec.chapterIndexes());
    }

    @Test
    void parsesCompactChapterDigits() {
        assertEquals(Set.of(3, 4, 5, 6),
                ScopeParser.parse("3456四章（电磁学）", 16, "standard").chapterIndexes());
        assertEquals(Set.of(3, 4, 5, 6),
                ScopeParser.parse("三四五六章", 16, "standard").chapterIndexes());
        assertEquals(Set.of(1, 2),
                ScopeParser.parse("1112章都看一下", 16, "standard").chapterIndexes());
    }

    @Test
    void parsesSimpleRangeWithoutDiPrefix() {
        assertEquals(Set.of(3, 4, 5, 6),
                ScopeParser.parse("3-6章", 16, "standard").chapterIndexes());
        assertEquals(Set.of(3, 4, 5, 6),
                ScopeParser.parse("第三章到第六章", 16, "standard").chapterIndexes());
        assertEquals(Set.of(3, 4, 5, 6),
                ScopeParser.parse("3-6章重点讲", 16, "standard").detailIndexes());
    }

    @Test
    void dateLikeTextDoesNotBecomeChapters() {
        assertTrue(ScopeParser.parse("2024-2025 第二学期 大学物理D 期末复习", 16, "standard")
                .allChapters());
    }

    @Test
    void detailScopeDoesNotFilterOtherChapters() {
        PlanSpec spec = ScopeParser.parse("给我出一个详细的复习大纲，其中详细讲解3456四章（电磁学）", 16, "standard");
        assertTrue(spec.allChapters());
        assertEquals(Set.of(), spec.chapterIndexes());
        assertEquals(Set.of(3, 4, 5, 6), spec.detailIndexes());
        assertEquals("deep", spec.depth());
    }

    @Test
    void onlyReviewKeepsChapterFilter() {
        PlanSpec spec = ScopeParser.parse("只复习第三章", 16, "standard");
        assertEquals(Set.of(3), spec.chapterIndexes());
        assertEquals(Set.of(), spec.detailIndexes());
    }

    @Test
    void detailSingleChapterKeepsAllChapters() {
        PlanSpec spec = ScopeParser.parse("详细讲第三章", 16, "standard");
        assertTrue(spec.allChapters());
        assertEquals(Set.of(3), spec.detailIndexes());
    }

    @Test
    void allChaptersWithDetailHintKeepsDetail() {
        PlanSpec spec = ScopeParser.parse("复习全部章节，重点讲解第3章", 16, "standard");
        assertTrue(spec.allChapters());
        assertEquals(Set.of(3), spec.detailIndexes());
    }

    @Test
    void allChaptersByDefault() {
        PlanSpec spec = ScopeParser.parse("帮我整理一份复习提纲", 6, "standard");
        assertTrue(spec.allChapters());
        assertEquals("standard", spec.depth());
    }

    @Test
    void detectsPracticeAndDepth() {
        PlanSpec practice = ScopeParser.parse("只看第二章并出 5 道题", 6, "standard");
        assertEquals(Set.of(2), practice.chapterIndexes());
        assertTrue(practice.needPractice());

        PlanSpec deep = ScopeParser.parse("详细讲第三章", 6, "standard");
        assertEquals("deep", deep.depth());
    }

    @Test
    void parsesPracticeCountsAndDefaults() {
        PlanSpec total = ScopeParser.parse("配 6 道题", 6, "standard");
        assertEquals(6, total.practiceTotal());
        assertEquals(0, total.practicePerChapter());

        PlanSpec perChapter = ScopeParser.parse("每章 2 道题", 6, "standard");
        assertEquals(2, perChapter.practicePerChapter());

        PlanSpec vague = ScopeParser.parse("配几道练习题", 6, "standard");
        assertFalse(vague.needPractice());

        PlanSpec none = ScopeParser.parse("给我一份复习大纲", 6, "standard");
        assertFalse(none.needPractice());

        PlanSpec negative = ScopeParser.parse("只看第三章，不要出题", 6, "standard");
        assertFalse(negative.needPractice());
        assertEquals(Set.of(3), negative.chapterIndexes());

        PlanSpec negativePractice = ScopeParser.parse("整理第 2 章，不需要练习题", 6, "standard");
        assertFalse(negativePractice.needPractice());

        PlanSpec uncapped = ScopeParser.parse("配 100 道题", 6, "standard");
        assertEquals(100, uncapped.practiceTotal());
        assertEquals(PracticeMode.EXACT, uncapped.practiceMode());
        assertEquals(100L, uncapped.practiceTarget());
        assertEquals(100L, uncapped.practiceMinimum());
    }

    @Test
    void parsesAtLeastAndAtMostWithoutClamping() {
        PlanSpec atLeast = ScopeParser.parse("至少 120 道题", 6, "standard");
        assertEquals(PracticeMode.AT_LEAST, atLeast.practiceMode());
        assertEquals(120L, atLeast.practiceMinimum());
        assertNull(atLeast.practiceTarget());
        assertNull(atLeast.practiceMaximum());

        PlanSpec atMost = ScopeParser.parse("最多 12 道题", 6, "standard");
        assertEquals(PracticeMode.AT_MOST, atMost.practiceMode());
        assertEquals(12L, atMost.practiceMaximum());
        assertEquals(0L, atMost.practiceMinimum());

        PlanSpec perChapter = ScopeParser.parse("每章最多 3 道", 6, "standard");
        assertEquals(PracticeMode.AT_MOST, perChapter.practiceMode());
        assertTrue(perChapter.practicePerChapterScope());
        assertEquals(3L, perChapter.practiceMaximum());

        PlanSpec none = ScopeParser.parse("只看公式", 6, "standard");
        assertEquals(PracticeMode.NONE, none.practiceMode());
    }

    @Test
    void formulaOnlyDisablesPractice() {
        PlanSpec spec = ScopeParser.parse("只看公式", 6, "standard");
        assertTrue(spec.formulaOnly());
        assertFalse(spec.needPractice());
        assertTrue(spec.allChapters());
    }
}