package com.examhelper.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.examhelper.billing.QuotaService;
import com.examhelper.billing.StopReasonArbiter;
import com.examhelper.config.ExamHelperProperties;
import com.examhelper.llm.LlmClient;
import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.Course;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.TaskRow;
import com.examhelper.practice.CrossChapterReuseService;
import com.examhelper.practice.PracticeGenerationService;
import com.examhelper.practice.PracticeRepository;
import com.examhelper.store.Db;
import com.examhelper.support.StubLlmServer;
import com.examhelper.support.TestIndexFixture;
import com.examhelper.util.Json;
import com.examhelper.web.ApiException;
import com.examhelper.write.PromptBuilder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** 使用真实 HTTP 客户端、SQLite 和完整生成流程验证格式修复及计量，不调用外部模型。 */
class WriterFormatRepairTest {
    @TempDir Path dir;

    private static final String FORMULA = "\\(v=\\frac{dx}{dt}+\\beta+\\theta\\)"
            + "\\[\\vec{a}=d\\vec{v}/dt\\]";
    private static final String BAD = """
            {"html":"<h2>第一章 质点运动学</h2><p>\\(v=\\frac{dx}{dt}\\) [S1]</p>","memory":"速度定义","citations":["S1"],"practices":[]}
            """;

    private static String good(String slot) {
        return Json.write(Map.of("html", "<h2>第一章 质点运动学</h2><h3>速度</h3>"
                        + "<p><span class=\"badge must\">必会</span>" + FORMULA + " [" + slot + "]</p>",
                "memory", "速度定义", "citations", List.of(slot), "practices", List.of()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"escape", "syntax", "emptyHtml", "enum"})
    void invalidOutputIsRegeneratedOnceAndAllTokensAreCounted(String kind) throws Exception {
        String invalid = switch (kind) {
            case "escape" -> BAD;
            case "syntax" -> "{\"html\":\"unfinished";
            case "emptyHtml" -> "{\"html\":\"\",\"memory\":\"\",\"citations\":[]}";
            default -> Json.write(Map.of("html", "<h2>第一章</h2>", "practices",
                    List.of(Map.of("sourceKind", "INVALID"))));
        };
        try (Fixture f = fixture()) {
            f.stub.contentSequence(invalid, good("S1"));
            TaskRow task = f.generate();
            assertEquals("DONE", task.status(), task.error());
            assertEquals(2, f.stub.calls());
            assertEquals(240, task.tokensUsed());
            assertEquals(2, f.db.listTraces(task.id()).size());
            var section = f.db.listSections(task.id()).getFirst();
            assertEquals(200, section.inputTokens());
            assertEquals(40, section.outputTokens());
            assertTrue(section.html().contains(FORMULA), section.html());
            assertTrue(Files.readString(Path.of(task.outputPath())).contains(FORMULA));
            var request = Json.MAPPER.readTree(f.stub.requestBodies().get(1));
            assertTrue(request.path("messages").get(1).path("content").asText()
                    .contains("【输出格式修正】"));
            assertFalse(request.has("response_format"));
            assertEquals(0, f.db.getTaskRewriteCount(task.id()), "格式修复不占用内容质检重写次数");
            assertTrue(f.db.listTaskEvents(task.id()).stream()
                    .anyMatch(e -> "WRITER_FORMAT_REPAIRED".equals(e.message())));
        }
    }

    @Test
    void sectionedProtocolWithRawLatexSucceedsInSingleCall() throws Exception {
        String sectioned = """
                <<<CONTENT>>>
                ## 第一章 质点运动学
                ### [必会] 速度
                - 定义：\\(v=\\frac{dx}{dt}+\\beta+\\theta\\)
                \\[\\vec{a}=d\\vec{v}/dt\\] [S1]
                <<<MEMORY>>>
                速度定义与加速度
                <<<CITATIONS>>>
                ["S1"]
                <<<PRACTICES>>>
                []
                """;
        try (Fixture f = fixture()) {
            f.stub.content(sectioned);
            TaskRow task = f.generate();
            assertEquals("DONE", task.status(), task.error());
            assertEquals(1, f.stub.calls());
            String html = f.db.listSections(task.id()).getFirst().html();
            assertTrue(html.contains("<span class=\"badge must\">必会</span>"), html);
            assertTrue(html.contains("\\(v=\\frac{dx}{dt}+\\beta+\\theta\\)"), html);
            assertTrue(html.contains("\\[\\vec{a}=d\\vec{v}/dt\\]"), html);
            assertTrue(Files.readString(Path.of(task.outputPath())).contains("必会"));
        }
    }

    @Test
    void legalEscapesArePreservedWithoutExtraCalls() throws Exception {
        try (Fixture f = fixture()) {
            f.stub.content(good("S1"));
            TaskRow task = f.generate();
            assertEquals("DONE", task.status(), task.error());
            assertEquals(1, f.stub.calls());
            assertTrue(f.db.listSections(task.id()).getFirst().html().contains(FORMULA));
        }
    }

    @Test
    void repeatedMalformedOutputFailsWithSpecificCodeAfterTwoCalls() throws Exception {
        try (Fixture f = fixture()) {
            f.stub.content(BAD);
            TaskRow task = f.generate();
            assertEquals("FAILED", task.status());
            assertEquals("MODEL_OUTPUT_INVALID", task.errorCode());
            assertEquals(2, f.stub.calls());
            assertEquals(240, task.tokensUsed());
            assertTrue(f.db.listSections(task.id()).isEmpty());
            assertTrue(task.error().contains("自动修正后仍无法解析"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void outputLengthLimitIsNotRetriedAsFormatError(boolean duringRepair) throws Exception {
        try (Fixture f = fixture()) {
            f.stub.content(BAD);
            if (duringRepair) f.stub.finishReasonSequence("stop", "length");
            else f.stub.finishReason("length");
            TaskRow task = f.generate();
            assertEquals("MODEL_OUTPUT_LIMIT", task.errorCode());
            assertEquals(duringRepair ? 2 : 1, f.stub.calls());
        }
    }

    @Test
    void reviewerRewriteUsesSameFormatRepairPath() throws Exception {
        try (Fixture f = fixture()) {
            f.stub.contentSequence(good("S9"), BAD, good("S1"));
            TaskRow task = f.generate();
            assertEquals("DONE", task.status(), task.error());
            assertEquals(3, f.stub.calls());
            assertEquals(1, f.db.getTaskRewriteCount(task.id()));
            assertTrue(f.db.listSections(task.id()).getFirst().html().contains(FORMULA));
        }
    }

    @Test
    void formatFailureDuringReviewerRewriteKeepsSpecificErrorCode() throws Exception {
        try (Fixture f = fixture()) {
            f.stub.contentSequence(good("S9"), BAD, BAD);
            TaskRow task = f.generate();
            assertEquals("MODEL_OUTPUT_INVALID", task.errorCode());
            assertEquals(3, f.stub.calls());
        }
    }

    @Test
    void quotaExhaustionPreventsFormatRepairCall() throws Exception {
        try (Fixture f = fixture()) {
            f.quotaChecksUntilStop.set(2); // 创建任务和首章入口通过，格式修复前拦截
            f.stub.content(BAD);
            TaskRow task = f.generate();
            assertEquals("PARTIAL", task.status(), task.error());
            assertEquals("QUOTA_EXHAUSTED", task.stopReason());
            assertEquals(1, f.stub.calls());
        }
    }

    @Test
    void userStopPreventsFormatRepairCall() throws Exception {
        try (Fixture f = fixture()) {
            f.stopAfterCall.set(true);
            f.stub.content(BAD);
            TaskRow task = f.generate();
            assertEquals("PARTIAL", task.status(), task.error());
            assertEquals("USER_STOPPED", task.stopReason());
            assertEquals(1, f.stub.calls());
        }
    }

    @Test
    void completedChapterSurvivesLaterFormatFailure() throws Exception {
        try (Fixture f = fixture()) {
            f.addChapter("2", "第二章 质点动力学");
            f.stub.contentSequence(good("S1"), BAD, BAD);
            TaskRow task = f.generate();
            assertEquals("MODEL_OUTPUT_INVALID", task.errorCode());
            assertEquals(3, f.stub.calls());
            assertEquals(1, f.db.listSections(task.id()).size());
            assertTrue(Files.readString(Path.of(task.outputPath())).contains(FORMULA));
        }
    }

    @Test
    void retryResumesOriginalTaskSkipsSavedChapterAndRestoresMemory() throws Exception {
        try (Fixture f = fixture()) {
            f.addChapter("2", "第二章 质点动力学");
            f.stub.contentSequence(good("S1"), BAD, BAD);
            TaskRow failed = f.generate();
            var first = f.db.listSections(failed.id()).getFirst();
            String originalPlan = f.db.getTaskPlan(failed.id());
            int oldTokens = failed.tokensUsed();
            f.stub.contentSequence(good("S1")).delayMs(100);
            TaskRow accepted = f.service.retryTask(failed.id());
            assertEquals(failed.id(), accepted.id());
            TaskRow duplicate = f.service.retryTask(failed.id());
            assertEquals(accepted.id(), duplicate.id());
            TaskRow done = f.await(failed.id());
            assertEquals("DONE", done.status(), done.error());
            assertNull(done.errorCode());
            assertNull(done.error());
            assertEquals(2, f.db.listSections(done.id()).size());
            assertEquals(first, f.db.listSections(done.id()).getFirst(), "首章ID/正文/摘要/用量不能改变");
            assertEquals(4, f.stub.calls(), "只补齐第二章，重复点击不增加调用");
            assertEquals(oldTokens + 120, done.tokensUsed());
            var before = Json.MAPPER.readTree(originalPlan);
            var after = Json.MAPPER.readTree(f.db.getTaskPlan(done.id()));
            assertEquals(before.path("chapters"), after.path("chapters"));
            assertEquals(1, f.db.listTasks("c").size(), "重试沿用同一任务");
            String prompt = Json.MAPPER.readTree(f.stub.requestBodies().getLast())
                    .path("messages").get(1).path("content").asText();
            assertTrue(prompt.contains("已生成章节的结构化记忆"));
            assertTrue(prompt.contains("速度定义"), "恢复已落库摘要中的衔接记忆");
        }
    }

    @Test
    void stoppedTaskCanResumeAndOldStopFlagsAreCleared() throws Exception {
        try (Fixture f = fixture()) {
            f.addChapter("2", "第二章 质点动力学");
            f.stopAfterCall.set(true);
            f.stub.content(good("S1"));
            TaskRow stopped = f.generate();
            assertEquals("PARTIAL", stopped.status());
            assertEquals(1, f.db.listSections(stopped.id()).size());
            f.service.retryTask(stopped.id());
            TaskRow done = f.await(stopped.id());
            assertEquals("DONE", done.status(), done.error());
            assertNull(done.stopReason());
            assertFalse(f.db.isTaskCancelRequested(done.id()));
            assertNull(f.db.pendingTaskStopReason(done.id()));
            assertEquals(2, f.stub.calls());
        }
    }

    @Test
    void retryStillChecksQuotaAndDoesNotMutateFailedTaskOnRejection() throws Exception {
        try (Fixture f = fixture()) {
            f.stub.content(BAD);
            TaskRow failed = f.generate();
            f.quotaChecksUntilStop.set(0);
            ApiException error = assertThrows(ApiException.class,
                    () -> f.service.retryTask(failed.id()));
            assertEquals("QUOTA_EXCEEDED", error.code());
            assertEquals(failed, f.db.getTask(failed.id()));
            assertEquals(2, f.stub.calls());
        }
    }

    @Test
    void retryRejectsMissingMaterialsAndMissingPlan() throws Exception {
        try (Fixture f = fixture()) {
            f.stub.content(BAD);
            TaskRow failed = f.generate();
            String plan = f.db.getTaskPlan(failed.id());
            f.db.setTaskPlan(failed.id(), null);
            assertEquals("TASK_PLAN_UNAVAILABLE", assertThrows(ApiException.class,
                    () -> f.service.retryTask(failed.id())).code());
            f.db.setTaskPlan(failed.id(), plan);
            f.db.updateSql("DELETE FROM chunk WHERE id='k1'");
            assertEquals("TASK_MATERIALS_CHANGED", assertThrows(ApiException.class,
                    () -> f.service.retryTask(failed.id())).code());
            assertEquals("FAILED", f.db.getTask(failed.id()).status());
            assertEquals(2, f.stub.calls());
        }
    }

    @Test
    void doneTaskDoesNotRegenerateAndAssemblyOnlyRetryDoesNotCallLlm() throws Exception {
        try (Fixture f = fixture()) {
            f.stub.content(good("S1"));
            TaskRow done = f.generate();
            assertEquals("TASK_NOT_RETRYABLE", assertThrows(ApiException.class,
                    () -> f.service.retryTask(done.id())).code());
            f.db.setTaskStatus(done.id(), "FAILED", "模拟组装阶段异常");
            f.quotaChecksUntilStop.set(0); // 已完整落库只需组装，不再消耗模型额度
            f.service.retryTask(done.id());
            assertEquals("DONE", f.await(done.id()).status());
            assertEquals(1, f.stub.calls());
        }
    }

    private Fixture fixture() throws Exception { return new Fixture(); }

    private final class Fixture implements AutoCloseable {
        final StubLlmServer stub = new StubLlmServer();
        final java.util.concurrent.ExecutorService executor = Executors.newSingleThreadExecutor();
        final AtomicInteger quotaChecksUntilStop = new AtomicInteger(Integer.MAX_VALUE);
        final AtomicBoolean stopAfterCall = new AtomicBoolean();
        final Db db;
        final GenerateService service;

        Fixture() throws Exception {
            ExamHelperProperties props = new ExamHelperProperties(dir.toString(), "",
                    new ExamHelperProperties.Llm(stub.baseUrl(), "test-key", "flash", "pro", 5, "false", 1),
                    new ExamHelperProperties.Index(4, 1, "false", 1024),
                    new ExamHelperProperties.Plan(4000, "standard", 30),
                    new ExamHelperProperties.Retrieve(8), new ExamHelperProperties.Write(8192, 12000),
                    new ExamHelperProperties.Review(false, 1, 400, ""),
                    new ExamHelperProperties.Quota(false, 120000, 200000, 1, 2000000),
                    new ExamHelperProperties.Baseline(0.7, 0.7),
                    new ExamHelperProperties.Auth(false, 168, 5, 15, "admin", "", 1200, false, false),
                    new ExamHelperProperties.Invite(8, 0, 10, false));
            db = new Db(props);
            db.init();
            db.insertCourse(new Course("c", "大学物理3", "HARD", 0));
            addChapter("1", "第一章 质点运动学");
            TestIndexFixture.markDone(db, "c");
            QuotaService quota = new QuotaService(db, props) {
                @Override public void requireMin(String ownerId) {
                    if (quotaChecksUntilStop.getAndDecrement() <= 0) {
                        throw new ApiException(429, "QUOTA_EXCEEDED", "今日额度不足");
                    }
                }
            };
            PracticeRepository repository = new PracticeRepository(db);
            LlmClient client = new LlmClient(props, db) {
                @Override public LlmResult chat(String owner, String taskId, String agent,
                        String chapter, String tier, String system, String user, boolean json,
                        int maxTokens) {
                    LlmResult result = super.chat(owner, taskId, agent, chapter, tier, system, user,
                            json, maxTokens);
                    if (stopAfterCall.getAndSet(false)) db.requestTaskCancel(taskId);
                    return result;
                }
            };
            service = new GenerateService(db, client, null, new GuideAssembler(db),
                    props, new PromptBuilder(), quota, new StopReasonArbiter(db),
                    new PracticeGenerationService(db, repository), repository,
                    new CrossChapterReuseService(repository), executor);
        }

        void addChapter(String suffix, String chapter) {
            String document = "d" + suffix;
            db.insertDocument(new DocumentRow(document, "c", chapter + ".pptx", "pptx", "LECTURE",
                    1, 100, 100, 0, "", "OK", 60, 0, 0), "hash" + suffix);
            db.insertChunk(new ChunkRow("k" + suffix, document, "c", 0, 1, 1, "SLIDE", "hash",
                    chapter + "。定义：速度是位移对时间的导数。公式：v=dx/dt。", 50, "速度定义", "必会"));
        }

        TaskRow generate() throws Exception {
            String id = service.createTask("c", "生成复习提纲").id();
            return await(id);
        }

        TaskRow await(String id) throws Exception {
            long deadline = System.currentTimeMillis() + 15000;
            while (service.isExecuting(id) && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertFalse(service.isExecuting(id), "任务未在时限内结束");
            return db.getTask(id);
        }

        @Override public void close() {
            executor.shutdownNow();
            stub.close();
        }
    }
}
