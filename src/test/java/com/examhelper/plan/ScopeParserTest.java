package com.examhelper.plan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
                ScopeParser.parse("详细讲解3456四章（电磁学）", 16, "standard").chapterIndexes());
        assertEquals(Set.of(3, 4, 5, 6),
                ScopeParser.parse("详细讲三四五六章", 16, "standard").chapterIndexes());
        assertEquals(Set.of(1, 2),
                ScopeParser.parse("1112章都看一下", 16, "standard").chapterIndexes());
    }

    @Test
    void parsesSimpleRangeWithoutDiPrefix() {
        assertEquals(Set.of(3, 4, 5, 6),
                ScopeParser.parse("3-6章重点讲", 16, "standard").chapterIndexes());
        assertEquals(Set.of(3, 4, 5, 6),
                ScopeParser.parse("第三章到第六章", 16, "standard").chapterIndexes());
    }

    @Test
    void dateLikeTextDoesNotBecomeChapters() {
        assertTrue(ScopeParser.parse("2024-2025 第二学期 大学物理D 期末复习", 16, "standard")
                .allChapters());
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
    void formulaOnlyDisablesPractice() {
        PlanSpec spec = ScopeParser.parse("只看公式", 6, "standard");
        assertTrue(spec.formulaOnly());
        assertFalse(spec.needPractice());
        assertTrue(spec.allChapters());
    }
}