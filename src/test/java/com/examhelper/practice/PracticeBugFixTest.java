package com.examhelper.practice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.agent.GenerateService;
import com.examhelper.agent.GuideAssembler;
import com.examhelper.billing.QuotaService;
import com.examhelper.billing.StopReasonArbiter;
import com.examhelper.config.ExamHelperProperties;
import com.examhelper.llm.LlmClient;
import com.examhelper.model.DomainEnums.AnswerOrigin;
import com.examhelper.model.DomainEnums.BankCategory;
import com.examhelper.model.DomainEnums.PracticeProcessing;
import com.examhelper.model.DomainEnums.PracticeSourceKind;
import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.Course;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.PracticeRequirement;
import com.examhelper.model.Models.QuestionLocation;
import com.examhelper.model.Models.QuestionUnit;
import com.examhelper.model.Models.SectionRow;
import com.examhelper.model.Models.TaskRow;
import com.examhelper.model.Models.WriterPractice;
import com.examhelper.plan.PlanControls;
import com.examhelper.store.Db;
import com.examhelper.support.StubLlmServer;
import com.examhelper.support.TestIndexFixture;
import com.examhelper.util.Json;
import com.examhelper.write.PromptBuilder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PracticeBugFixTest {

    @TempDir
    Path tempDir;

    private Db openDb(String subDir) {
        ExamHelperProperties props = new ExamHelperProperties(
                tempDir.resolve(subDir).toString(), "", null, null,
                null, null, null, null, null, null, null, null);
        Db db = new Db(props);
        db.init();
        return db;
    }

    @Test
    void crossChapterReuseResolvesQualifiedTargetKeysWithoutNullConstraintFailure() {
        Db db = openDb("reuse");
        PracticeRepository repo = new PracticeRepository(db);
        String courseId = Json.id();
        String examId = Json.id();
        String chunkId = Json.id();
        String taskId = Json.id();
        db.insertCourse(new Course(courseId, "高数", "HARD", System.currentTimeMillis()), null);
        db.insertDocument(new DocumentRow(examId, courseId, "真题.pdf", "pdf", "EXAM",
                1, 100, 100, 0, null, "OK", 50, 0, 0), "sha-exam");
        db.insertChunk(new ChunkRow(chunkId, examId, courseId, 0, 1, 1, "PAGE",
                "真题", "1. 求极限", 20, null, "必会"));
        repo.replaceDocument(courseId, examId, "EXAM", 0L, List.of(
                new QuestionUnitExtractor.Draft("1. 求极限", "1. 求极限\n答案：1", "1", "解析",
                        List.of(1), List.of(new QuestionLocation(chunkId, 0, 0, 6, "PAGE", 1, 1)))));
        List<QuestionUnit> units = repo.listUnits(courseId, 0L);
        assertEquals(1, units.size());
        QuestionUnit unit = units.get(0);

        db.insertTask(new TaskRow(taskId, courseId, "生成", "RUNNING", null, 100, null,
                System.currentTimeMillis(), 0, null, "standard", true, null, 0, null));

        WriterPractice firstPractice = new WriterPractice(
                "求极限值", "1", "直接代入", PracticeSourceKind.BANK, BankCategory.EXAM,
                PracticeProcessing.ORIGINAL, AnswerOrigin.SOURCE,
                List.of("P1", "P1"), List.of(), "q1");
        repo.commitChapter(taskId, new PracticeRepository.ChapterCommit(
                new SectionRow(Json.id(), taskId, 0, "第一章", "<h2>第一章</h2>", "{}", 10, 10),
                0, "OK", 5L, false, 0,
                List.of(new PracticeRepository.BatchItem(
                        firstPractice, unit.familyId(), Map.of("P:P1", unit.unitId()),
                        false, null, null))));

        CrossChapterReuseService reuse = new CrossChapterReuseService(repo);
        List<PracticeRepository.BatchItem> supplemented = reuse.supplement(
                taskId, "第二章", PracticeRequirement.exact(1), 0);
        assertEquals(1, supplemented.size());
        assertEquals(unit.unitId(), PracticeRepository.resolveSlotTarget(
                supplemented.get(0).slotTargets(), "P", "P1"));

        // 模拟无效槽位 S99 与重复槽位，确认不触发表约束崩溃
        WriterPractice extraPractice = new WriterPractice(
                "自编题", "答案2", "解析2", PracticeSourceKind.SELF, null, null,
                AnswerOrigin.MODEL_DERIVED, List.of(), List.of("S99", "S99"), "q2");
        List<PracticeRepository.BatchItem> chapterTwoItems = new java.util.ArrayList<>(supplemented);
        chapterTwoItems.add(new PracticeRepository.BatchItem(extraPractice, null, Map.of(),
                false, null, null));
        repo.commitChapter(taskId, new PracticeRepository.ChapterCommit(
                new SectionRow(Json.id(), taskId, 1, "第二章", "<h2>第二章</h2>", "{}", 10, 10),
                1, "OK", 5L, false, 0, chapterTwoItems));

        List<PracticeRepository.Delivered> delivered = repo.listPractices(taskId);
        assertEquals(3, delivered.size());
        assertEquals(unit.unitId(), repo.targetId(delivered.get(1).practiceId(), "P", "P1"));
    }

    @Test
    void repairsSingleBackslashLatexInsidePracticesJson() throws Exception {
        // 用 __BS__ 构造模型实际输出的单反斜杠 LaTeX（例如 \(\frac{\beta}{\theta}\)）
        String raw = """
                <<<CONTENT>>>
                ## 第一章 函数与极限
                ### [必会] 极限定义
                - 结论：__BS__(__BS__lim_{x__BS__to 0}__BS__frac{__BS__sin x}{x}=1__BS__) [S1]。
                <<<MEMORY>>>
                第一章包含重要极限。
                <<<CITATIONS>>>
                ["S1"]
                <<<PRACTICES>>>
                [
                  {
                    "stem": "计算 __BS__(__BS__lim_{x__BS__to 0} __BS__frac{__BS__sin(__BS__beta x)}{__BS__theta x}__BS__)，其中 __BS__(__BS__theta __BS__neq 0__BS__)。\\n保留分数形式。",
                    "answer": "__BS__(__BS__frac{__BS__beta}{__BS__theta}__BS__)",
                    "analysis": "利用等价无穷小 __BS__(__BS__sin u __BS__sim u__BS__) 与线性性质 __BS__[__BS__frac{__BS__beta x}{__BS__theta x}=__BS__frac{__BS__beta}{__BS__theta}__BS__]。",
                    "sourceKind": "self",
                    "bankCategory": null,
                    "processing": null,
                    "answerOrigin": "model_derived",
                    "pSlots": [],
                    "sSlots": ["S1"],
                    "identityText": "limit-beta-theta"
                  }
                ]
                """.replace("__BS__", "\\");
        var method = GenerateService.class.getDeclaredMethod("parseWriter", String.class);
        method.setAccessible(true);
        Object parsed = method.invoke(new GenerateService(null, null, null, null, null, null,
                null, null, null, null, null, null), raw);
        var practicesField = parsed.getClass().getDeclaredMethod("practices");
        practicesField.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<WriterPractice> practices = (List<WriterPractice>) practicesField.invoke(parsed);
        assertEquals(1, practices.size());
        WriterPractice item = practices.get(0);
        assertTrue(item.stem().contains("\\frac{\\sin(\\beta x)}{\\theta x}"), item.stem());
        assertTrue(item.stem().contains("\n保留分数形式。"), item.stem());
        assertTrue(item.answer().contains("\\(\\frac{\\beta}{\\theta}\\)"), item.answer());
        assertTrue(item.analysis().contains("\\[\\frac{\\beta x}{\\theta x}=\\frac{\\beta}{\\theta}\\]"),
                item.analysis());
        assertEquals(PracticeSourceKind.SELF, item.sourceKind());
        assertEquals(AnswerOrigin.MODEL_DERIVED, item.answerOrigin());
    }

    @Test
    void assemblerIncludesPracticeSChunkInSourcesTable() throws Exception {
        Db db = openDb("guide");
        PracticeRepository repo = new PracticeRepository(db);
        GuideAssembler assembler = new GuideAssembler(db);
        var field = GuideAssembler.class.getDeclaredField("practiceRepository");
        field.setAccessible(true);
        field.set(assembler, repo);

        String courseId = Json.id();
        String docId = Json.id();
        String bodyChunkId = Json.id();
        String practiceOnlyChunkId = Json.id();
        String taskId = Json.id();

        Course course = new Course(courseId, "物理", "HARD", System.currentTimeMillis());
        db.insertCourse(course, null);
        DocumentRow doc = new DocumentRow(docId, courseId, "第一章/讲义.pptx", "pptx", "LECTURE",
                2, 200, 200, 0, null, "OK", 100, 0, 0);
        db.insertDocument(doc, "sha-lec");
        db.insertChunk(new ChunkRow(bodyChunkId, docId, courseId, 0, 1, 1, "SLIDE",
                "第一章", "正文引用片段", 30, "正文摘要", "必会"));
        db.insertChunk(new ChunkRow(practiceOnlyChunkId, docId, courseId, 1, 2, 2, "SLIDE",
                "第一章", "仅被练习题引用的教学片段原文", 30, "练习出处摘要", "常考"));

        TaskRow task = new TaskRow(taskId, courseId, "生成", "DONE", null, 100, null,
                System.currentTimeMillis(), System.currentTimeMillis(), null, "standard",
                true, null, 0, null);
        db.insertTask(task);
        SectionRow sec = new SectionRow(Json.id(), taskId, 0, "第一章",
                "<h2>第一章</h2><article class=\"topic\" data-priority=\"必会\"><h3>牛顿定律</h3><p>要点 [S1]</p></article>",
                "{}", 10, 10);
        WriterPractice practice = new WriterPractice(
                "推导动量守恒条件", "合外力为零", "由牛顿第二定律积分得到",
                PracticeSourceKind.SELF, null, null, AnswerOrigin.MODEL_DERIVED,
                List.of(), List.of("S2"), "momentum");
        repo.commitChapter(taskId, new PracticeRepository.ChapterCommit(
                sec, 0, "OK", 5L, false, 0,
                List.of(new PracticeRepository.BatchItem(practice, null,
                        Map.of("S:S2", practiceOnlyChunkId), false, null, null))));

        Map<String, DocumentRow> docs = new LinkedHashMap<>();
        docs.put(docId, doc);
        List<GenerateService.PlanChapter> plan = List.of(new GenerateService.PlanChapter(
                "第一章", List.of(bodyChunkId, practiceOnlyChunkId), 60,
                Map.of("S1", bodyChunkId, "S2", practiceOnlyChunkId), "standard", 1));

        String html = assembler.assemble(course, task, db.listSections(taskId), docs, plan);
        assertNotNull(html);
        assertTrue(html.contains("href=\"#src-" + practiceOnlyChunkId + "\""));
        assertTrue(html.contains("id=\"src-" + practiceOnlyChunkId + "\""));
        assertTrue(html.contains("仅被练习题引用的教学片段原文"));
        assertFalse(html.contains("来源缺失"));
    }

    @Test
    void retrievesUnnumberedExamByKeywordsAndSupplementsShortfallToTarget() throws Exception {
        try (StubLlmServer stub = new StubLlmServer()) {
            ExamHelperProperties props = stubProps("e2e-supplement", stub.baseUrl());
            Db db = new Db(props);
            db.init();
            PracticeRepository repo = new PracticeRepository(db);
            ExecutorService executor = Executors.newSingleThreadExecutor();
            try {
                String courseId = Json.id();
                String ch1DocId = Json.id();
                String lectureDocId = Json.id();
                String examDocId = Json.id();
                String ch1ChunkId = Json.id();
                String lectureChunkId = Json.id();
                String examChunk1 = Json.id();
                String examChunk2 = Json.id();
                String examChunkOther = Json.id();
                db.insertCourse(new Course(courseId, "大学物理", "HARD", System.currentTimeMillis()), null);
                db.insertDocument(new DocumentRow(ch1DocId, courseId, "1质点运动学.pdf", "pdf", "LECTURE",
                        1, 200, 200, 0, null, "OK", 80, 0, 0), "sha-lec1");
                db.insertChunk(new ChunkRow(ch1ChunkId, ch1DocId, courseId, 0, 1, 1, "PAGE",
                        "运动学", "位置矢量、速度、加速度。", 40, "运动学基础", "常考"));
                db.insertDocument(new DocumentRow(lectureDocId, courseId, "6电磁感应.pdf", "pdf", "LECTURE",
                        1, 200, 200, 0, null, "OK", 80, 0, 0), "sha-lec6");
                db.insertChunk(new ChunkRow(lectureChunkId, lectureDocId, courseId, 0, 1, 1, "PAGE",
                        "电磁感应", "法拉第电磁感应定律、自感电动势、互感电动势、位移电流、感应电动势方向（楞次定律）。",
                        60, "法拉第电磁感应定律、互感电动势与位移电流", "必会"));
                db.upsertChunkIndex(lectureChunkId, "法拉第电磁感应定律、互感电动势与位移电流",
                        "[\"法拉第电磁感应定律\",\"互感电动势\",\"自感电动势\",\"位移电流\",\"楞次定律\"]",
                        "必会", "LLM");

                db.insertDocument(new DocumentRow(examDocId, courseId,
                        "2024-2025 第二学期 大学物理D 期末试卷.pdf", "pdf", "EXAM",
                        3, 300, 300, 0, null, "OK", 120, 0, 0), "sha-exam-unnumbered");
                db.insertChunk(new ChunkRow(examChunk1, examDocId, courseId, 0, 1, 1, "PAGE",
                        "期末", "10、两个线圈互感为M12，求互感电动势大小。", 40, null, "常考"));
                db.insertChunk(new ChunkRow(examChunk2, examDocId, courseId, 1, 2, 2, "PAGE",
                        "期末", "9、自感为0.25H的线圈电流变化时求自感电动势。", 40, null, "常考"));
                db.insertChunk(new ChunkRow(examChunkOther, examDocId, courseId, 2, 3, 3, "PAGE",
                        "期末", "第1章 质点曲线运动的速度与加速度。", 40, null, "常考"));
                repo.replaceDocument(courseId, examDocId, "EXAM", 0L, List.of(
                        new QuestionUnitExtractor.Draft("10、两个线圈互感为M12，求互感电动势大小。",
                                "10、两个线圈互感为M12，求互感电动势大小。", "M12 dI/dt", "按互感电动势定义求解",
                                List.of(), List.of(new QuestionLocation(examChunk1, 0, 0, 20, "PAGE", 1, 1))),
                        new QuestionUnitExtractor.Draft("9、自感为0.25H的线圈电流变化时求自感电动势。",
                                "9、自感为0.25H的线圈电流变化时求自感电动势。", "0.5V", "由自感电动势公式 L dI/dt 求解",
                                List.of(), List.of(new QuestionLocation(examChunk2, 1, 0, 20, "PAGE", 2, 2))),
                        new QuestionUnitExtractor.Draft("第1章 质点运动题A",
                                "第1章 质点运动题A", "v=dx/dt", "第1章运动学题",
                                List.of(1), List.of(new QuestionLocation(examChunkOther, 2, 0, 10, "PAGE", 3, 3))),
                        new QuestionUnitExtractor.Draft("第1章 质点运动题B",
                                "第1章 质点运动题B", "a=dv/dt", "第1章运动学题",
                                List.of(1), List.of(new QuestionLocation(examChunkOther, 2, 0, 10, "PAGE", 3, 3))),
                        new QuestionUnitExtractor.Draft("第1章 质点运动题C",
                                "第1章 质点运动题C", "r(t)", "第1章运动学题",
                                List.of(1), List.of(new QuestionLocation(examChunkOther, 2, 0, 10, "PAGE", 3, 3)))));
                TestIndexFixture.markDone(db, courseId);

                String firstReply = """
                        <<<CONTENT>>>
                        ## 第六章 电磁感应
                        ### [必会] 电磁感应定律与自感互感
                        - 法拉第电磁感应定律与互感电动势 [S1]。
                        <<<MEMORY>>>
                        第六章覆盖法拉第电磁感应定律、自感与互感。
                        <<<CITATIONS>>>
                        ["S1"]
                        <<<PRACTICES>>>
                        [
                          {
                            "stem": "两个线圈互感为 M12，求互感电动势。",
                            "answer": "\\\\(M_{12}\\\\frac{di}{dt}\\\\)",
                            "analysis": "由互感电动势定义直接得出。",
                            "sourceKind": "BANK",
                            "bankCategory": "EXAM",
                            "processing": "ORIGINAL",
                            "answerOrigin": "SOURCE",
                            "pSlots": ["P1"],
                            "sSlots": [],
                            "identityText": "bank-p1"
                          },
                          {
                            "stem": "自感 0.25H 线圈求自感电动势。",
                            "answer": "0.5V",
                            "analysis": "由自感公式求得。",
                            "sourceKind": "BANK",
                            "bankCategory": "EXAM",
                            "processing": "ORIGINAL",
                            "answerOrigin": "SOURCE",
                            "pSlots": ["P2"],
                            "sSlots": [],
                            "identityText": "bank-p2"
                          }
                        ]
                        """;
                // 补题返回 3 道 SELF（刻意含单反斜杠 LaTeX 测试容错）
                String supplementReply = """
                        [
                          {
                            "stem": "求静止长直螺线管单位长度磁通量变化的感应电动势 __BS__(__BS__frac{d__BS__Phi}{dt}__BS__)。",
                            "answer": "__BS__(N__BS__frac{d__BS__Phi}{dt}__BS__)",
                            "analysis": "根据法拉第电磁感应定律直接求解。",
                            "sourceKind": "SELF",
                            "bankCategory": null,
                            "processing": null,
                            "answerOrigin": "MODEL_DERIVED",
                            "pSlots": [],
                            "sSlots": ["S1"],
                            "identityText": "self-1"
                          },
                          {
                            "stem": "说明位移电流在安培环路定理中的物理意义。",
                            "answer": "维持传导电流不连续处环路积分的自洽性。",
                            "analysis": "由麦克斯韦全电流定律可得。",
                            "sourceKind": "SELF",
                            "bankCategory": null,
                            "processing": null,
                            "answerOrigin": "MODEL_DERIVED",
                            "pSlots": [],
                            "sSlots": ["S1"],
                            "identityText": "self-2"
                          },
                          {
                            "stem": "判断闭合线框离开磁场区域时的感应电流方向。",
                            "answer": "感应电流产生的磁通量阻碍原磁通量减小。",
                            "analysis": "直接应用楞次定律判定。",
                            "sourceKind": "SELF",
                            "bankCategory": null,
                            "processing": null,
                            "answerOrigin": "MODEL_DERIVED",
                            "pSlots": [],
                            "sSlots": ["S1"],
                            "identityText": "self-3"
                          }
                        ]
                        """.replace("__BS__", "\\");
                stub.contentSequence(firstReply, supplementReply);

                GenerateService service = newService(props, db, repo, executor);
                TaskRow task = service.createTask(courseId, "整理第六章",
                        new PlanControls(null, Set.of("第六章 电磁感应"), "standard", 5, true));
                TaskRow done = await(service, db, task.id());

                assertEquals("DONE", done.status(), done.error());
                assertEquals(0, db.getTaskRewriteCount(task.id()), "补题到位后不应消耗整章重写次数");
                List<PracticeRepository.Delivered> delivered = repo.listPractices(task.id());
                assertEquals(5, delivered.size());
                long bankCount = delivered.stream()
                        .filter(d -> d.practice().sourceKind() == PracticeSourceKind.BANK).count();
                long selfCount = delivered.stream()
                        .filter(d -> d.practice().sourceKind() == PracticeSourceKind.SELF).count();
                assertEquals(2L, bankCount, "应命中并交付 2 道未标章号期末真题");
                assertEquals(3L, selfCount, "不足的 3 道应由 AI 自编补齐");
                assertTrue(db.listReviewFindings(task.id()).stream()
                        .noneMatch(f -> "PRACTICE_COUNT_MISMATCH".equals(f.rule())));

                String guideHtml = Files.readString(Path.of(done.outputPath()));
                assertTrue(guideHtml.contains("真题·原题"));
                assertTrue(guideHtml.contains("自编·答案为模型推导"));
                assertTrue(guideHtml.contains("P1 题库原文"));
                assertTrue(guideHtml.contains("P2 题库原文"));
                assertFalse(guideHtml.contains("来源缺失"));
            } finally {
                executor.shutdownNow();
            }
        }
    }

    @Test
    void supplementsAllSelfPracticesWhenBankIsEmptyAndWriterReturnsEmpty() throws Exception {
        try (StubLlmServer stub = new StubLlmServer()) {
            ExamHelperProperties props = stubProps("e2e-empty-bank", stub.baseUrl());
            Db db = new Db(props);
            db.init();
            PracticeRepository repo = new PracticeRepository(db);
            ExecutorService executor = Executors.newSingleThreadExecutor();
            try {
                String courseId = Json.id();
                String docId = Json.id();
                String chunkId = Json.id();
                db.insertCourse(new Course(courseId, "物理", "HARD", System.currentTimeMillis()), null);
                db.insertDocument(new DocumentRow(docId, courseId, "1运动学.pdf", "pdf", "LECTURE",
                        1, 200, 200, 0, null, "OK", 80, 0, 0), "sha-lec1");
                db.insertChunk(new ChunkRow(chunkId, docId, courseId, 0, 1, 1, "PAGE",
                        "运动学", "瞬时速度 v=dx/dt，切向加速度决定速率变化率。", 50, "速度与加速度", "必会"));
                TestIndexFixture.markDone(db, courseId);

                String writerEmptyPractices = """
                        <<<CONTENT>>>
                        ## 第一章 运动学
                        ### [必会] 瞬时速度与加速度
                        - 定义：\\(v=\\frac{dx}{dt}\\) [S1]。
                        <<<MEMORY>>>
                        第一章介绍速度与加速度定义。
                        <<<CITATIONS>>>
                        ["S1"]
                        <<<PRACTICES>>>
                        []
                        """;
                String supplementTwoSelf = """
                        [
                          {
                            "stem": "已知质点运动方程 x=2t^2，求 t=3s 时的瞬时速度。",
                            "answer": "12 m/s",
                            "analysis": "对位置求导得 v=4t，代入 t=3s。",
                            "sourceKind": "SELF",
                            "bankCategory": null,
                            "processing": null,
                            "answerOrigin": "MODEL_DERIVED",
                            "pSlots": [],
                            "sSlots": ["S1"],
                            "identityText": "kin-1"
                          },
                          {
                            "stem": "说明圆周运动中切向加速度与法向加速度的物理作用。",
                            "answer": "切向加速度改变速度大小，法向加速度改变速度方向。",
                            "analysis": "按自然坐标系加速度分解结论回答。",
                            "sourceKind": "SELF",
                            "bankCategory": null,
                            "processing": null,
                            "answerOrigin": "MODEL_DERIVED",
                            "pSlots": [],
                            "sSlots": [],
                            "identityText": "kin-2"
                          }
                        ]
                        """;
                stub.contentSequence(writerEmptyPractices, supplementTwoSelf);

                GenerateService service = newService(props, db, repo, executor);
                TaskRow task = service.createTask(courseId, "整理复习提纲",
                        new PlanControls(null, Set.of("第一章 运动学"), "standard", 2, true));
                TaskRow done = await(service, db, task.id());

                assertEquals("DONE", done.status(), done.error());
                List<PracticeRepository.Delivered> delivered = repo.listPractices(task.id());
                assertEquals(2, delivered.size());
                assertTrue(delivered.stream()
                        .allMatch(d -> d.practice().sourceKind() == PracticeSourceKind.SELF));
                assertFalse(repo.targets(delivered.get(1).practiceId()).isEmpty(),
                        "自编题缺少 sSlots 时应自动补入有效 S 出处");
                assertTrue(db.listReviewFindings(task.id()).stream()
                        .noneMatch(f -> f.severity().equals("FATAL")));
            } finally {
                executor.shutdownNow();
            }
        }
    }

    private ExamHelperProperties stubProps(String subDir, String baseUrl) {
        return new ExamHelperProperties(
                tempDir.resolve(subDir).toString(), "",
                new ExamHelperProperties.Llm(baseUrl, "test-key", "deepseek-flash", "deepseek-v4-pro",
                        15, "false", 1),
                new ExamHelperProperties.Index(10, 1, "false", 0),
                new ExamHelperProperties.Plan(4000, "standard", 30),
                new ExamHelperProperties.Retrieve(8),
                new ExamHelperProperties.Write(8192, 12000),
                new ExamHelperProperties.Review(false, 1, 400, ""),
                new ExamHelperProperties.Quota(false, 120000, 200000, 1, 2000000),
                new ExamHelperProperties.Baseline(0.7, 0.7),
                new ExamHelperProperties.Auth(false, 168, 5, 15, "admin", "", 1200, false, false),
                new ExamHelperProperties.Invite(8, 0, 10, false));
    }

    private GenerateService newService(ExamHelperProperties props, Db db,
                                       PracticeRepository repo, ExecutorService executor)
            throws Exception {
        GuideAssembler assembler = new GuideAssembler(db);
        var field = GuideAssembler.class.getDeclaredField("practiceRepository");
        field.setAccessible(true);
        field.set(assembler, repo);
        return new GenerateService(db, new LlmClient(props, db), null, assembler,
                props, new PromptBuilder(), new QuotaService(db, props),
                new StopReasonArbiter(db), new PracticeGenerationService(db, repo), repo,
                new CrossChapterReuseService(repo), executor);
    }

    private static TaskRow await(GenerateService service, Db db, String id) throws Exception {
        long deadline = System.currentTimeMillis() + 15000;
        while (service.isExecuting(id) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertFalse(service.isExecuting(id), "任务未在时限内结束");
        return db.getTask(id);
    }
}
