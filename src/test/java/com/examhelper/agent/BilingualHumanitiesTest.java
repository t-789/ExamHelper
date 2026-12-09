package com.examhelper.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.config.ExamHelperProperties;
import com.examhelper.model.DomainEnums.AnswerOrigin;
import com.examhelper.model.DomainEnums.PracticeSourceKind;
import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.Course;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.PracticeRequirement;
import com.examhelper.model.Models.SectionRow;
import com.examhelper.model.Models.TaskRow;
import com.examhelper.model.Models.WriterPractice;
import com.examhelper.plan.PlanControls;
import com.examhelper.plan.PlanSpec;
import com.examhelper.practice.PracticeRepository;
import com.examhelper.retrieve.CitationMap;
import com.examhelper.store.Db;
import com.examhelper.write.MarkdownMathRenderer;
import com.examhelper.write.PromptBuilder;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BilingualHumanitiesTest {

    @TempDir
    Path dir;

    @Test
    void englishHumanitiesPromptUsesSeminarStructureAndCasePrompts() {
        PromptBuilder builder = new PromptBuilder();
        Course course = new Course("c1", "AI Ethics", "HUMANITIES", 0);
        ChunkRow chunk = new ChunkRow("k1", "d1", "c1", 0, 2, 2, "SLIDE", "Fairness",
                "Algorithmic fairness compares demographic parity against equalized odds.", 25,
                "Fairness criteria overview", "必会");
        DocumentRow doc = new DocumentRow("d1", "c1", "Lecture1_Fairness.pdf", "pdf", "LECTURE",
                12, 1000, 900, 0, null, "OK", 200, 0, 0);

        PromptBuilder.Prompt prompt = builder.build(course, "Focus on ethical frameworks",
                "Chapter 1: Fairness", "standard", PracticeRequirement.exact(2), false,
                List.of(chunk), Map.of("d1", doc), CitationMap.of(List.of(chunk)), "", false,
                List.of(), "", "", "en");

        assertEquals(PromptBuilder.FIXED_PREFIX_EN, prompt.system());
        assertTrue(prompt.coursePrefix().contains("Humanities / Ethics seminar"));
        assertTrue(prompt.coursePrefix().contains("Key Arguments & Counterarguments"));
        assertTrue(prompt.variableSuffix().contains("Case Analysis or Discussion Prompt"));
        assertTrue(prompt.variableSuffix().contains("Key Discussion Points"));
        assertTrue(prompt.variableSuffix().contains("Lecture1_Fairness.pdf · slide 2"));
    }

    @Test
    void englishBadgesRenderAndNormalizeToCanonicalPriorities() {
        String md = """
                ## Chapter 1: Algorithmic Bias
                ### [Core] Demographic Parity
                - Equal selection rate across groups [S1].
                ### [High-Freq] COMPAS Case Study
                - False positive disparity [S1].
                ### [Context] Historical Context
                - Early credit scoring debates [S1].
                ### [Ref] EU AI Act Risk Tiers
                - High-risk Annex III checklist [S1].
                """;
        String rendered = MarkdownMathRenderer.toHtml(md);
        assertTrue(rendered.contains("<span class=\"badge must\">Core</span>"));
        assertTrue(rendered.contains("<span class=\"badge often\">High-Freq</span>"));
        assertTrue(rendered.contains("<span class=\"badge know\">Context</span>"));
        assertTrue(rendered.contains("<span class=\"badge lookup\">Ref</span>"));

        String normalized = GenerateService.normalizeTopics(rendered);
        assertTrue(normalized.contains("data-priority=\"必会\""));
        assertTrue(normalized.contains("data-priority=\"常考\""));
        assertTrue(normalized.contains("data-priority=\"了解\""));
        assertTrue(normalized.contains("data-priority=\"查表定位\""));
    }

    @Test
    void englishHumanitiesGuideIncludesTransparencySummaryAndCaseDiscussionLabels() throws Exception {
        Db db = new Db(props());
        db.init();
        PracticeRepository practiceRepo = new PracticeRepository(db);
        Course course = new Course("c1", "AI Ethics", "HUMANITIES", 0);
        db.insertCourse(course);
        DocumentRow okDoc = new DocumentRow("d1", "c1", "Week1/Algorithmic_Fairness.pdf", "pdf",
                "LECTURE", 10, 1200, 1000, 0, null, "OK", 250, 0, 0);
        DocumentRow lowDoc = new DocumentRow("d2", "c1", "Week1/Scanned_Case.pdf", "pdf",
                "LECTURE", 5, 20, 10, 5, "Scanned PDF with insufficient text", "LOW_TEXT", 5, 0, 0);
        db.insertDocument(okDoc, "sha1");
        db.insertDocument(lowDoc, "sha2");
        db.insertChunk(new ChunkRow("k1", "d1", "c1", 0, 4, 4, "PAGE", "Fairness",
                "Fairness impossibility theorem shows calibration and equalized odds conflict.",
                30, "Impossibility of simultaneous fairness metrics", "必会"));

        PlanSpec spec = new PlanSpec(java.util.Set.of(), java.util.Set.of(), "standard",
                1, 0, false, "Focus on ethics", com.examhelper.model.DomainEnums.PracticeMode.EXACT,
                1L, 1L, null, false, "en");
        TaskRow task = new TaskRow("t1", "c1", "Focus on ethics", "DONE", null, 0, null, 0, 0,
                null, "standard", true, com.examhelper.util.Json.write(spec), 0, null);
        db.insertTask(task);

        SectionRow section = new SectionRow("s1", "t1", 0, "Chapter 1: Fairness",
                "<article class=\"topic\" data-priority=\"必会\"><h3><span class=\"badge must\">Core</span> Impossibility Theorem</h3><p>Metrics trade off [S1].</p></article>",
                "{}", 100, 80);
        WriterPractice discussion = new WriterPractice(
                "Evaluate whether a university should deploy automated proctoring.",
                "Balance academic integrity against student privacy and disparate false-positive rates.",
                "Apply consequentialist harm analysis alongside Kantian autonomy arguments.",
                PracticeSourceKind.SELF, null, null, AnswerOrigin.MODEL_DERIVED,
                List.of(), List.of("S1"), "proctoring-case");
        practiceRepo.commitChapter("t1", new PracticeRepository.ChapterCommit(
                section, 0, "OK", 5, false, 0,
                List.of(new PracticeRepository.BatchItem(
                        discussion, null, Map.of("S:S1", "k1"), false, null, null))));

        GuideAssembler assembler = new GuideAssembler(db);
        var field = GuideAssembler.class.getDeclaredField("practiceRepository");
        field.setAccessible(true);
        field.set(assembler, practiceRepo);

        List<GenerateService.PlanChapter> plan = List.of(new GenerateService.PlanChapter(
                "Chapter 1: Fairness", List.of("k1"), 30, Map.of("S1", "k1"), "standard", 1));
        String html = assembler.assemble(course, task, List.of(section),
                Map.of("d1", okDoc, "d2", lowDoc), plan);

        assertTrue(html.contains("<html lang=\"en\">"));
        assertTrue(html.contains("AI Ethics · Study Guide"));
        assertTrue(html.contains("AI Transparency &amp; Academic Integrity Summary"));
        assertTrue(html.contains("Active Recall Mode"));
        assertTrue(html.contains("Algorithmic_Fairness.pdf · p. 4"));
        assertTrue(html.contains("Case Analysis &amp; Discussion Prompts"));
        assertTrue(html.contains("Key Discussion Points:"));
        assertTrue(html.contains("Suggested Reasoning:"));
        assertTrue(html.contains("Model-Derived (Not Instructor-Verified)"));
        assertTrue(html.contains("1 low-text/error file(s)"));
        assertFalse(html.contains("期末复习指南"));
    }

    @Test
    void mergeSpecPreservesLanguageControl() {
        PlanSpec base = new PlanSpec(java.util.Set.of(), java.util.Set.of(), "standard",
                0, 0, false, "test");
        PlanControls controls = new PlanControls(null, java.util.Set.of("Chapter 1"), "deep",
                2, true, "en");
        PlanSpec merged = GenerateService.mergeSpec(base, controls, java.util.Set.of(1), false);
        assertEquals("en", merged.language());
        assertTrue(merged.isEnglish());
        assertEquals("deep", merged.depth());
    }

    @Test
    void englishPromptEnforcesCrossLingualTranslationForChineseSources() {
        PromptBuilder builder = new PromptBuilder();
        Course course = new Course("c1", "概率论与数理统计", "HARD", 0);
        ChunkRow chunk = new ChunkRow("k1", "d1", "c1", 0, 2, 2, "SLIDE", "第一章",
                "样本空间与随机事件：可重复、结果不止一个、结果不可预知。", 30,
                "样本空间与随机事件", "必会");
        DocumentRow doc = new DocumentRow("d1", "c1", "第一章/1-1 事件关系与概率公理.pptx", "pptx",
                "LECTURE", 9, 1000, 900, 0, null, "OK", 200, 0, 0);
        PromptBuilder.PracticeMaterial bank = new PromptBuilder.PracticeMaterial(
                "P1", "u1", "f1", com.examhelper.model.DomainEnums.BankCategory.EXAM,
                "设事件 A 与 B 相互独立，P(A)=0.4，P(B)=0.5。求 P(A∪B)。",
                "0.7", "由独立性 P(AB)=0.2。", "真题/模拟卷.docx", "PARAGRAPH", 1);

        PromptBuilder.Prompt prompt = builder.build(course, "Generate comprehensive study guide",
                "第一章", "standard", PracticeRequirement.exact(1), false,
                List.of(chunk), Map.of("d1", doc), CitationMap.of(List.of(chunk)), "", false,
                List.of(bank), "", "", "en");

        assertTrue(prompt.system().contains("LANGUAGE REQUIREMENT (STRICT)"));
        assertTrue(prompt.system().contains("translate and synthesize them into English"));
        assertTrue(prompt.variableSuffix().contains("translate any non-English stem/answer/analysis into English"));
        assertTrue(prompt.variableSuffix().contains("[Mandatory Output Language Check]"));
    }

    @Test
    void englishReviewRulesFlagUntranslatedChineseBodyAndPractice() {
        ChunkRow chunk = new ChunkRow("k1", "d1", "c1", 0, 2, 2, "SLIDE", "第一章",
                "样本空间与随机事件", 20, "摘要", "必会");
        DocumentRow doc = new DocumentRow("d1", "c1", "1-1 事件关系与概率公理.pptx", "pptx",
                "LECTURE", 9, 1000, 900, 0, null, "OK", 200, 0, 0);
        Map<String, String> slots = Map.of("S1", "k1");

        String chineseDriftHtml = """
                <h2>第一章 随机事件与概率</h2>
                <article class="topic" data-priority="必会">
                <h3><span class="badge must">Core</span> 随机试验与样本空间</h3>
                <p>本章建立整个课程的语言基础，先用集合刻画样本空间与随机事件，再用公理化方法定义概率 [S1]。</p>
                </article>
                """;
        var driftFindings = com.examhelper.review.ReviewRules.check(
                "第一章", chineseDriftHtml, slots, id -> chunk, id -> doc, "en");
        assertTrue(driftFindings.stream().anyMatch(f ->
                com.examhelper.review.ReviewRules.LANGUAGE_MISMATCH.equals(f.rule()) && f.fatal()));

        // Same Chinese HTML is valid under zh mode
        var zhFindings = com.examhelper.review.ReviewRules.check(
                "第一章", chineseDriftHtml, slots, id -> chunk, id -> doc, "zh");
        assertFalse(zhFindings.stream().anyMatch(f ->
                com.examhelper.review.ReviewRules.LANGUAGE_MISMATCH.equals(f.rule())));

        // Clean English HTML with parenthetical Chinese filename reference should NOT trigger R7
        String cleanEnglishHtml = """
                <h2>Chapter 1: Random Events and Probability</h2>
                <article class="topic" data-priority="必会">
                <h3><span class="badge must">Core</span> Sample Space and Random Events</h3>
                <p>A random experiment is repeatable with multiple unpredictable outcomes [S1].
                For full summary tables (see 1-1 事件关系与概率公理.pptx, slide 9).</p>
                </article>
                """;
        var okFindings = com.examhelper.review.ReviewRules.check(
                "第一章", cleanEnglishHtml, slots, id -> chunk, id -> doc, "en");
        assertFalse(okFindings.stream().anyMatch(f ->
                com.examhelper.review.ReviewRules.LANGUAGE_MISMATCH.equals(f.rule())));

        // Practice language check
        var practiceRules = new com.examhelper.review.PracticeReviewRules();
        WriterPractice zhPractice = new WriterPractice(
                "设事件 A 与 B 相互独立，P(A)=0.4，P(B)=0.5，求 P(A∪B)。",
                "0.7", "由独立性可得 P(AB)=0.2，再由加法公式求得 0.7。",
                PracticeSourceKind.SELF, null, null, AnswerOrigin.MODEL_DERIVED,
                List.of(), List.of("S1"), "indep-1");
        var practiceDrift = practiceRules.check("第一章", PracticeRequirement.exact(1),
                List.of(zhPractice), Map.of(), false, "en");
        assertTrue(practiceDrift.stream().anyMatch(f ->
                com.examhelper.review.PracticeReviewRules.LANGUAGE_MISMATCH.equals(f.rule())
                        && f.fatal()));

        WriterPractice enPractice = new WriterPractice(
                "Suppose events A and B are independent with P(A)=0.4 and P(B)=0.5. Find P(A ∪ B).",
                "P(A ∪ B) = 0.7.", "By independence, P(AB) = 0.2, so P(A ∪ B) = 0.4 + 0.5 - 0.2 = 0.7.",
                PracticeSourceKind.SELF, null, null, AnswerOrigin.MODEL_DERIVED,
                List.of(), List.of("S1"), "indep-1");
        var practiceOk = practiceRules.check("第一章", PracticeRequirement.exact(1),
                List.of(enPractice), Map.of(), false, "en");
        assertFalse(practiceOk.stream().anyMatch(f ->
                com.examhelper.review.PracticeReviewRules.LANGUAGE_MISMATCH.equals(f.rule())));
    }

    @Test
    void englishGuideTocUsesRenderedH2TitleAndEnglishContextHelpersAvoidChineseLabels() throws Exception {
        Db db = new Db(props());
        db.init();
        Course course = new Course("c1", "概率论与数理统计", "HARD", 0);
        db.insertCourse(course);
        DocumentRow doc = new DocumentRow("d1", "c1", "第一章/1-1.pptx", "pptx", "LECTURE",
                9, 1000, 900, 0, null, "OK", 200, 0, 0);
        db.insertDocument(doc, "sha1");
        ChunkRow c1 = new ChunkRow("k1", "d1", "c1", 0, 2, 2, "SLIDE", "第一章",
                "Sample space", 20, "Summary 1", "必会");
        ChunkRow c2 = new ChunkRow("k2", "d1", "c1", 1, 3, 3, "SLIDE", "第一章",
                "Event relations", 20, "Summary 2", "常考");
        db.insertChunk(c1);
        db.insertChunk(c2);

        PlanSpec spec = new PlanSpec(java.util.Set.of(), java.util.Set.of(), "standard",
                0, 0, false, "Generate comprehensive study guide",
                com.examhelper.model.DomainEnums.PracticeMode.NONE, null, 0L, null, false, "en");
        TaskRow task = new TaskRow("t1", "c1", "Generate comprehensive study guide", "DONE",
                null, 0, null, 0, 0, null, "standard", false,
                com.examhelper.util.Json.write(spec), 0, null);
        db.insertTask(task);

        SectionRow section = new SectionRow("s1", "t1", 0, "第一章",
                "<h2>Chapter 1: Random Events &amp; Probability</h2>"
                        + "<article class=\"topic\" data-priority=\"必会\">"
                        + "<h3><span class=\"badge must\">Core</span> Sample Space</h3>"
                        + "<p>Events are subsets of the sample space [S1].</p></article>",
                "{}", 100, 80);
        GuideAssembler assembler = new GuideAssembler(db);
        String html = assembler.assemble(course, task, List.of(section), Map.of("d1", doc),
                List.of(new GenerateService.PlanChapter("第一章", List.of("k1"), 20,
                        Map.of("S1", "k1"), "standard", 0)));

        assertTrue(html.contains("<li><a href=\"#sec-0\">Chapter 1: Random Events &amp; Probability</a></li>"));
        assertFalse(html.contains("<li><a href=\"#sec-0\">第一章</a></li>"));

        // English MemoryCompressor & chapter outline formatting
        var mem = com.examhelper.write.MemoryCompressor.compress("Chapter 1",
                "<h3>Sample Space</h3><p>Pitfall: Mutually exclusive is not independent.</p><p>P(A)=1</p>",
                "Covers axioms", List.of("S1"));
        String renderedMem = com.examhelper.write.MemoryCompressor.render(List.of(mem), 800, true);
        assertTrue(renderedMem.contains("Concepts="));
        assertTrue(renderedMem.contains("Pitfalls="));
        assertFalse(renderedMem.contains("概念="));

        String outline = GenerateService.buildChapterOutline(
                List.of(c1, c2), List.of("k1"), Map.of("d1", doc),
                Map.of("k2", List.of("Events", "Probability")), true);
        assertTrue(outline.contains("slide 3 [High-Freq]"));
        assertTrue(outline.contains("(keywords: Events, Probability)"));
        assertFalse(outline.contains("关键词"));
    }

    private ExamHelperProperties props() {
        return new ExamHelperProperties(dir.toString(), null, null, null, null, null, null, null,
                null, null, null, null);
    }
}
