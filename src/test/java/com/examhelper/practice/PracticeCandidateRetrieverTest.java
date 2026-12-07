package com.examhelper.practice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.agent.KnowledgeMap;
import com.examhelper.model.DomainEnums.BankCategory;
import com.examhelper.model.DomainEnums.PracticeMatchType;
import com.examhelper.model.DomainEnums.QuestionUnitStatus;
import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.QuestionUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PracticeCandidateRetrieverTest {

    private final PracticeCandidateRetriever retriever = new PracticeCandidateRetriever();

    @Test
    void usedQuestionAlwaysSortsAfterFreshQuestion() {
        QuestionUnit usedNumber = unit("u1", "f1", BankCategory.EXAM, List.of(1), "第一章 极限");
        QuestionUnit freshName = unit("u2", "f2", BankCategory.HOMEWORK, List.of(),
                "第一章 极限的计算");
        DocumentRow exam = document("d1", "exam.pdf");
        DocumentRow homework = document("d2", "homework.pdf");

        List<PracticeCandidateRetriever.Candidate> result = retriever.retrieve("第一章 极限",
                List.of(usedNumber, freshName), Map.of("d1", exam, "d2", homework), Set.of("f1"));

        assertEquals(2, result.size());
        assertEquals("u2", result.get(0).unit().unitId());
        assertFalse(result.get(0).usedInTask());
        assertEquals("u1", result.get(1).unit().unitId());
        assertTrue(result.get(1).usedInTask());
    }

    @Test
    void genericBodyWordsDoNotCreateCandidates() {
        QuestionUnit unrelated = unit("u1", "f1", BankCategory.EXAM, List.of(),
                "讨论一般问题");
        List<PracticeCandidateRetriever.Candidate> result = retriever.retrieve("第一章 极限",
                List.of(unrelated), Map.of("d1", document("d1", "资料.pdf")), Set.of());
        assertTrue(result.isEmpty());
    }

    @Test
    void matchesUnnumberedExamByChapterKeywordsAndRanksByHitCount() {
        QuestionUnit twoHits = unit("u1", "f1", BankCategory.EXAM, List.of(),
                "10. 有两个线圈，线圈1对线圈2的互感为M21，求互感电动势大小。");
        QuestionUnit threeHits = unit("u2", "f2", BankCategory.EXAM, List.of(),
                "9. 金属棒切割磁感线产生感应电动势，根据楞次定律判断线圈中感应电流方向。");
        QuestionUnit unrelated = unit("u3", "f3", BankCategory.EXAM, List.of(),
                "1. 质点沿x轴做匀加速直线运动，求位移。");
        DocumentRow exam = document("d1", "2024-2025 第二学期 大学物理D 期末试卷.pdf");
        List<String> keywords = List.of("互感电动势", "自感电动势", "位移电流", "感应电动势", "楞次定律", "感应电流", "线圈");

        List<PracticeCandidateRetriever.Candidate> result = retriever.retrieve(
                "第六章 电磁感应", keywords,
                List.of(twoHits, unrelated, threeHits),
                Map.of("d1", exam), Set.of());

        assertEquals(2, result.size());
        assertEquals("u2", result.get(0).unit().unitId());
        assertEquals(PracticeMatchType.TOPIC_KEYWORD, result.get(0).matchType());
        assertEquals(List.of("感应电动势", "感应电流", "楞次定律", "线圈"),
                result.get(0).matchedTerms());
        assertEquals("u1", result.get(1).unit().unitId());
        assertEquals(List.of("互感电动势", "线圈"), result.get(1).matchedTerms());
    }

    @Test
    void normalizesKangxiRadicalsAndSearchesFullTextAndAnalysis() {
        QuestionUnit kangxiUnit = new QuestionUnit(
                "u1", "f1", "c1", "d1", BankCategory.EXAM, 0,
                "20. 对某⼀定波⻓的垂直⼊射光，求光栅屏幕上的主极⼤条件。",
                "20. 对某⼀定波⻓的垂直⼊射光，求光栅屏幕上的主极⼤条件。\n解答：利用光栅方程计算。",
                null, "由衍射光栅公式及光栅常数判定主极大级次",
                List.of(), 0, QuestionUnitStatus.ACTIVE, List.of());
        DocumentRow exam = document("d1", "25-26-2-大学物理D-期末.pdf");
        List<String> keywords = List.of("衍射光栅", "光栅常数", "垂直入射", "主极大", "波长");

        List<PracticeCandidateRetriever.Candidate> result = retriever.retrieve(
                "第十章 光的衍射", keywords,
                List.of(kangxiUnit), Map.of("d1", exam), Set.of());

        assertEquals(1, result.size());
        assertEquals(PracticeMatchType.TOPIC_KEYWORD, result.get(0).matchType());
        assertTrue(result.get(0).matchedTerms().contains("垂直入射"));
        assertTrue(result.get(0).matchedTerms().contains("衍射光栅"));
        assertTrue(result.get(0).matchedTerms().contains("主极大"));
        assertTrue(result.get(0).matchedTerms().contains("光栅常数"));
        assertTrue(result.get(0).matchedTerms().contains("波长"));
    }

    @Test
    void doesNotMatchExplicitlyNumberedOtherChapterViaTopicKeywords() {
        QuestionUnit chapterTwoQuestion = unit("u1", "f1", BankCategory.HOMEWORK, List.of(2),
                "求线圈中的感应电动势与楞次定律方向。");
        DocumentRow hw = document("d1", "第二章习题.pdf");

        List<PracticeCandidateRetriever.Candidate> result = retriever.retrieve(
                "第六章 电磁感应", List.of("感应电动势", "楞次定律", "线圈"),
                List.of(chapterTwoQuestion), Map.of("d1", hw), Set.of());

        assertTrue(result.isEmpty(), "已明确标注其他章号的题目不应通过主题关键词跨章捞入");
    }

    @Test
    void buildChapterKeywordsFiltersHighDfAndFallsBackToSummaries() {
        DocumentRow d1 = document("d1", "1质点运动学.pdf");
        DocumentRow d2 = document("d2", "2质点动力学.pdf");
        DocumentRow d3 = document("d3", "3静电场.pdf");
        DocumentRow d4 = document("d4", "6电磁感应.pdf");
        List<KnowledgeMap.Chapter> chapters = List.of(
                new KnowledgeMap.Chapter("第一章 质点运动学", List.of(d1),
                        List.of(chunk("c1", "d1", "位置矢量、速度、高频公共词"))),
                new KnowledgeMap.Chapter("第二章 质点动力学", List.of(d2),
                        List.of(chunk("c2", "d2", "牛顿第二定律、动量守恒、高频公共词"))),
                new KnowledgeMap.Chapter("第三章 静电场", List.of(d3),
                        List.of(chunk("c3", "d3", "高斯定理、电势、高频公共词"))),
                new KnowledgeMap.Chapter("第六章 电磁感应", List.of(d4),
                        List.of(chunk("c4", "d4", "法拉第定律、互感电动势、高频公共词"))));

        Map<String, List<String>> kpByChunk = Map.of(
                "c1", List.of("位置矢量", "高频公共词"),
                "c2", List.of("牛顿第二定律", "高频公共词"),
                "c3", List.of("高斯定理", "高频公共词")
                // c4 故意不放 knowledge_points，测试回退到 summary
        );

        Map<String, List<String>> keywords = PracticeGenerationService.buildChapterKeywords(
                chapters, kpByChunk);
        assertFalse(keywords.get("第六章 电磁感应").contains("高频公共词"));
        assertTrue(keywords.get("第六章 电磁感应").contains("法拉第定律"));
        assertTrue(keywords.get("第六章 电磁感应").contains("互感电动势"));
    }

    private static ChunkRow chunk(String id, String docId, String summary) {
        return new ChunkRow(id, docId, "c1", 0, 1, 1, "PAGE", "", summary, 10, summary, "常考");
    }

    private static QuestionUnit unit(String id, String family, BankCategory role,
                                     List<Integer> chapters, String stem) {
        return new QuestionUnit(id, family, "c1", "d1", role, 0, stem, stem, null, null,
                chapters, 0, QuestionUnitStatus.ACTIVE, List.of());
    }

    private static DocumentRow document(String id, String path) {
        return new DocumentRow(id, "c1", path, "pdf", "EXAM", 1, 10, 10, 0, "", "OK",
                10, 0, 0);
    }
}