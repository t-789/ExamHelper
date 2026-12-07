package com.examhelper.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import com.examhelper.review.LlmReviewer;
import com.examhelper.store.Db;
import com.examhelper.support.StubLlmServer;
import com.examhelper.support.TestIndexFixture;
import com.examhelper.util.Json;
import com.examhelper.write.PromptBuilder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 验证章节并发生成、全课骨架前缀、乱序完成按章序组装、任务级重写上限与异步 Reviewer。
 */
class GenerateParallelTest {

    @TempDir
    Path dir;

    @Test
    void chaptersExecuteInParallelShareGlobalSkeletonAndAssembleInOrder() throws Exception {
        try (Fixture f = new Fixture(4, true, 1)) {
            f.addChapter("1", "第一章 概率基础", "条件概率、全概率公式");
            f.addChapter("2", "第二章 一维随机变量", "分布函数、密度函数");
            f.addChapter("3", "第三章 数字特征", "数学期望、方差");
            TestIndexFixture.markDone(f.db, "c");

            // 三章同时在途时屏障立即放行，证明不是串行执行；且按章号逆序返回仍应按序拼装
            f.stub.requestAware()
                    .barrier(3, 5000)
                    .delaySequence(350, 280, 200, 0, 0, 0);

            String taskId = f.service.createTask("c", "生成全课提纲").id();
            long waitDeadline = System.currentTimeMillis() + 5000;
            List<Integer> observedRunning = List.of();
            while (System.currentTimeMillis() < waitDeadline) {
                List<Integer> current = f.service.runningChapterIndices(taskId);
                if (current.size() > observedRunning.size()) {
                    observedRunning = current;
                }
                if (observedRunning.size() >= 3 || !f.service.isExecuting(taskId)) {
                    break;
                }
                Thread.sleep(10);
            }
            assertEquals(List.of(0, 1, 2), observedRunning, "并发运行期间应能观测到 3 章同时处于生成中");

            TaskRow done = f.await(taskId);

            assertEquals("DONE", done.status(), done.error());
            assertTrue(f.service.runningChapterIndices(taskId).isEmpty(), "终态后在途章集合必须清空");
            assertEquals(0, f.stub.barrierTimeouts(), "3 章必须真实并发到达屏障");
            assertTrue(f.stub.maxConcurrent() >= 3,
                    "期望并发度 >= 3，实际=" + f.stub.maxConcurrent());
            assertEquals(3, f.stub.calls(StubLlmServer.AgentKind.WRITER));
            assertEquals(3, f.stub.calls(StubLlmServer.AgentKind.REVIEWER));

            var sections = f.db.listSections(taskId);
            assertEquals(3, sections.size());
            assertEquals("第一章 概率基础", sections.get(0).chapter());
            assertEquals("第二章 一维随机变量", sections.get(1).chapter());
            assertEquals("第三章 数字特征", sections.get(2).chapter());

            List<String> writerBodies = f.stub.requestBodies(StubLlmServer.AgentKind.WRITER);
            for (String body : writerBodies) {
                String userMsg = Json.MAPPER.readTree(body).path("messages").get(1)
                        .path("content").asText();
                assertTrue(userMsg.contains("全课知识脉络"), "每章应携带预置全课骨架");
                assertTrue(userMsg.contains("第一章 概率基础"));
                assertTrue(userMsg.contains("第二章 一维随机变量"));
                assertTrue(userMsg.contains("第三章 数字特征"));
            }

            var planNode = Json.MAPPER.readTree(f.db.getTaskPlan(taskId));
            assertTrue(planNode.path("globalSkeleton").asText("").contains("第一章 概率基础"),
                    "plan_json 应持久化 globalSkeleton 供前端展示");

            String guide = Files.readString(Path.of(done.outputPath()));
            int p1 = guide.indexOf("第一章 概率基础");
            int p2 = guide.indexOf("第二章 一维随机变量");
            int p3 = guide.indexOf("第三章 数字特征");
            assertTrue(p1 > 0 && p2 > p1 && p3 > p2, "乱序返回后指南章节顺序仍必须正确");
            assertTrue(f.db.listTraces(taskId).stream()
                    .filter(t -> "Reviewer".equals(t.agent())).count() == 3);
        }
    }

    @Test
    void parallelRewriteStillRespectsTaskLevelMaxRewrite() throws Exception {
        try (Fixture f = new Fixture(2, false, 1)) {
            f.addChapter("1", "第一章 概率基础", "条件概率");
            f.addChapter("2", "第二章 一维随机变量", "分布函数");
            TestIndexFixture.markDone(f.db, "c");

            String badCited = """
                    <<<CONTENT>>>
                    ## 第一章 概率基础
                    ### [必会] 条件概率
                    - 错误槽位 [S9]
                    <<<MEMORY>>>
                    记忆
                    <<<CITATIONS>>>
                    ["S9"]
                    <<<PRACTICES>>>
                    []
                    """;
            String goodCited = """
                    <<<CONTENT>>>
                    ## 章节
                    ### [必会] 知识点
                    - 正常出处 \\(P(A)=1\\) [S1]
                    <<<MEMORY>>>
                    记忆
                    <<<CITATIONS>>>
                    ["S1"]
                    <<<PRACTICES>>>
                    []
                    """;
            f.stub.contentSequence(badCited, badCited, goodCited, goodCited);

            String taskId = f.service.createTask("c", "生成全课提纲").id();
            TaskRow done = f.await(taskId);
            assertEquals("DONE", done.status(), done.error());
            assertEquals(1, f.db.getTaskRewriteCount(taskId), "并发下任务级重写上限仍只能触发 1 次");
            assertEquals(3, f.stub.calls(StubLlmServer.AgentKind.WRITER),
                    "2 章首版 + 仅 1 次重写 = 3 次 Writer");
            assertEquals(2, f.db.listSections(taskId).size());
            assertFalse(f.db.listReviewFindings(taskId).isEmpty());
        }
    }

    @Test
    void parallelFailurePreservesCompletedChaptersAndRetryResumesRemaining() throws Exception {
        try (Fixture f = new Fixture(2, false, 0)) {
            f.addChapter("1", "第一章 概率基础", "条件概率");
            f.addChapter("2", "第二章 一维随机变量", "分布函数");
            TestIndexFixture.markDone(f.db, "c");

            String okSection = """
                    <<<CONTENT>>>
                    ## 第一章 概率基础
                    ### [必会] 条件概率
                    - 定义 \\(P(A|B)=\\frac{P(AB)}{P(B)}\\) [S1]
                    <<<MEMORY>>>
                    条件概率定义
                    <<<CITATIONS>>>
                    ["S1"]
                    <<<PRACTICES>>>
                    []
                    """;
            String badSection = "{\"html\":\"broken";
            f.stub.contentSequence(okSection, badSection, badSection);
            f.stub.delaySequence(10, 120, 120);

            String taskId = f.service.createTask("c", "生成提纲").id();
            TaskRow failed = f.await(taskId);
            assertEquals("FAILED", failed.status());
            assertEquals("MODEL_OUTPUT_INVALID", failed.errorCode());
            assertEquals(1, f.db.listSections(taskId).size(), "已完成章节必须保留");

            f.stub.contentSequence(okSection).delaySequence(0);
            f.service.retryTask(taskId);
            TaskRow done = f.await(taskId);
            assertEquals("DONE", done.status(), done.error());
            assertEquals(2, f.db.listSections(taskId).size(), "续跑后补齐剩余章节");
        }
    }

    @Test
    void queuedPendingTaskCancelsImmediatelyAndNeverInvokesLlm() throws Exception {
        String okSection = """
                <<<CONTENT>>>
                ## 第一章 概率基础
                ### [必会] 条件概率
                - 定义：\\(P(A|B)=\\frac{P(AB)}{P(B)}\\) [S1]。
                <<<MEMORY>>>
                条件概率定义。
                <<<CITATIONS>>>
                ["S1"]
                <<<PRACTICES>>>
                []
                """;
        try (Fixture f = new Fixture(1, false, 0)) {
            f.addChapter("1", "第一章 概率基础", "条件概率");
            String nowTs = String.valueOf(System.currentTimeMillis());
            f.db.createIndexJob("idx-q", "c", null, 1, 1, 1, 1, 0, "llm", 1L);
            f.db.updateSql("UPDATE index_job SET status='DONE',phase='DONE',map_complete=1,"
                    + "map_version=1,finished_at=? WHERE job_id='idx-q'", Long.parseLong(nowTs));

            // 第一个任务占用单线程执行器 800ms，第二个任务处于 PENDING 排队状态
            f.stub.contentSequence(okSection, okSection).delaySequence(800, 0);
            String firstId = f.service.createTask("c", "任务一").id();
            long waitStart = System.currentTimeMillis();
            while (!"RUNNING".equals(f.db.getTask(firstId).status())
                    && System.currentTimeMillis() - waitStart < 5000) {
                Thread.sleep(15);
            }
            assertEquals("RUNNING", f.db.getTask(firstId).status());

            String queuedId = f.service.createTask("c", "任务二").id();
            assertEquals("PENDING", f.db.getTask(queuedId).status());
            assertTrue(f.service.isExecuting(queuedId));

            StopReasonArbiter arbiter = new StopReasonArbiter(f.db);
            assertEquals(com.examhelper.model.DomainEnums.ControlResult.ACCEPTED,
                    arbiter.requestTaskStop(queuedId, com.examhelper.model.DomainEnums.StopReason.USER_STOPPED));
            f.service.cancelQueued(queuedId);

            TaskRow canceled = f.db.getTask(queuedId);
            assertEquals("PARTIAL", canceled.status());
            assertEquals("USER_STOPPED", canceled.stopReason());
            assertFalse(f.service.isExecuting(queuedId), "排队取消后应立即释放执行标记");

            TaskRow firstDone = f.await(firstId);
            assertEquals("DONE", firstDone.status(), firstDone.error());
            Thread.sleep(150);
            assertEquals("PARTIAL", f.db.getTask(queuedId).status(), "第一个任务完成后排队任务不得启动");
            assertEquals(1, f.stub.calls(), "排队已取消任务不得调用模型");
            assertTrue(f.db.listSections(queuedId).isEmpty());
        }
    }

    private final class Fixture implements AutoCloseable {
        final StubLlmServer stub = new StubLlmServer(8);
        final ExecutorService executor = Executors.newSingleThreadExecutor();
        final Db db;
        final GenerateService service;

        Fixture(int chapterConcurrency, boolean reviewLlm, int maxRewrite) throws Exception {
            ExamHelperProperties props = new ExamHelperProperties(dir.toString(), "",
                    new ExamHelperProperties.Llm(stub.baseUrl(), "test-key", "flash", "pro",
                            15, "false", 1, "auto", "low"),
                    new ExamHelperProperties.Index(4, 1, "false", 1024),
                    new ExamHelperProperties.Plan(4000, "standard", 30),
                    new ExamHelperProperties.Retrieve(8),
                    new ExamHelperProperties.Write(8192, 12000, chapterConcurrency),
                    new ExamHelperProperties.Review(reviewLlm, maxRewrite, 400, "",
                            true, 24000, "disabled"),
                    new ExamHelperProperties.Quota(false, 120000, 200000, 1, 2000000),
                    new ExamHelperProperties.Baseline(0.7, 0.7),
                    new ExamHelperProperties.Auth(false, 168, 5, 15, "admin", "", 1200,
                            false, false),
                    new ExamHelperProperties.Invite(8, 0, 10, false));
            db = new Db(props);
            db.init();
            db.insertCourse(new Course("c", "概率论", "HARD", 0));
            PracticeRepository repository = new PracticeRepository(db);
            LlmClient client = new LlmClient(props, db);
            service = new GenerateService(db, client, new LlmReviewer(client),
                    new GuideAssembler(db), props, new PromptBuilder(),
                    new QuotaService(db, props), new StopReasonArbiter(db),
                    new PracticeGenerationService(db, repository), repository,
                    new CrossChapterReuseService(repository), executor);
        }

        void addChapter(String suffix, String chapter, String summary) {
            String docId = "d" + suffix;
            db.insertDocument(new DocumentRow(docId, "c", chapter + ".pptx", "pptx", "LECTURE",
                    1, 100, 100, 0, "", "OK", 60, 0, 0), "hash" + suffix);
            db.insertChunk(new ChunkRow("k" + suffix, docId, "c", 0, 1, 1, "SLIDE", "h" + suffix,
                    chapter + "：" + summary + "。", 50, summary, "必会"));
        }

        TaskRow await(String taskId) throws Exception {
            long deadline = System.currentTimeMillis() + 20000;
            while (service.isExecuting(taskId) && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertFalse(service.isExecuting(taskId), "任务超时未结束");
            return db.getTask(taskId);
        }

        @Override
        public void close() {
            executor.shutdownNow();
            stub.close();
        }
    }
}
