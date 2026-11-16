package com.examhelper.index;

import static com.examhelper.index.IndexTestSupport.awaitTerminal;
import static com.examhelper.index.IndexTestSupport.seedFile;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.billing.QuotaService;
import com.examhelper.billing.StopReasonArbiter;
import com.examhelper.config.ExamHelperProperties;
import com.examhelper.config.IndexBudgetProperties;
import com.examhelper.llm.LlmClient;
import com.examhelper.model.DomainEnums.ControlResult;
import com.examhelper.model.DomainEnums.StopReason;
import com.examhelper.model.Models.Course;
import com.examhelper.model.Models.IndexJobRow;
import com.examhelper.model.Models.IndexRunRow;
import com.examhelper.model.Models.UserRow;
import com.examhelper.store.Db;
import com.examhelper.support.StubLlmServer;
import com.examhelper.web.dto.IndexStartResponse;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 索引双闸门：日额度与独立预算分别形成唯一 PARTIAL 原因，不混用、不重复计费。 */
class IndexQuotaBudgetTest {

    @TempDir
    Path dir;

    @Test
    void dailyQuotaExhaustionAfterBatchStopsBeforeNextLlmCall() throws Exception {
        try (StubLlmServer stub = new StubLlmServer()) {
            stub.requestAware().usage(150, 0, 100);
            ExamHelperProperties props = properties(stub.baseUrl(), 1, true, true,
                    400, 200, 120000);
            Db db = openDb(props);
            seedUser(db, "u1", 400);
            seedCourse(db, "c-quota", "u1");
            seedFile(db, "c-quota", "d1", "第一章/a.pptx", 2);
            ExecutorService executor = IndexTestSupport.executor();
            try {
                IndexService service = service(db, props, 120000, executor);
                service.start("c-quota");
                IndexJobRow job = awaitTerminal(db, "c-quota");

                assertEquals("PARTIAL", job.status());
                assertEquals("QUOTA_EXHAUSTED", job.stopReason(), "日额度候选必须唯一");
                assertEquals(2, job.totalChunks());
                assertEquals(1, job.processedChunks(), "首批后额度不足，第二片不得再调用");
                assertEquals(250, job.tokensUsed(), "已发生用量必须保留");
                assertEquals(1, stub.calls(), "额度耗尽后不得发起新的 LLM 调用");
                assertEquals(1, db.indexedChunkIds("c-quota").size());
                assertEquals(250, db.usedTokensOn("u1", LocalDate.now().toString()));
                assertEquals(1, db.listTraces("course:c-quota").size(),
                        "未索引片段不得产生 trace");

                IndexRunRow run = db.getIndexRun(job.currentRunId());
                assertEquals("PARTIAL", run.status());
                assertEquals("QUOTA_EXHAUSTED", run.stopReason());
                assertFalse(run.stopRequested(), "额度停止不是用户停止");
                assertEquals(0, run.failedBatches(), "额度停止不得记为 LLM 失败回退");
                assertNull(job.lastError(), "额度停止不得落入规则摘要回退错误");
            } finally {
                executor.shutdownNow();
            }
        }
    }

    @Test
    void budgetThresholdAfterBatchStopsWithoutQuotaOrFallback() throws Exception {
        try (StubLlmServer stub = new StubLlmServer()) {
            stub.requestAware().usage(100, 0, 50);
            ExamHelperProperties props = properties(stub.baseUrl(), 1, false, false,
                    200000, 200, 120000);
            Db db = openDb(props);
            seedCourse(db, "c-budget", null);
            seedFile(db, "c-budget", "d1", "第一章/a.pptx", 3);
            ExecutorService executor = IndexTestSupport.executor();
            try {
                IndexService service = service(db, props, 200, executor);
                service.start("c-budget");
                IndexJobRow job = awaitTerminal(db, "c-budget");

                assertEquals("PARTIAL", job.status());
                assertEquals("BUDGET_EXHAUSTED", job.stopReason(), "预算候选必须唯一");
                assertEquals(2, job.processedChunks(), "跨阈值批次保留，后续批次不再调用");
                assertEquals(300, job.tokensUsed(), "跨 run 累计用量不得清零");
                assertEquals(200, job.tokenBudget(), "token_budget 记录准入阈值快照");
                assertEquals(2, stub.calls());
                assertEquals(2, db.listTraces("course:c-budget").size());
                assertEquals(2, db.indexedChunkIds("c-budget").size());

                IndexRunRow run = db.getIndexRun(job.currentRunId());
                assertEquals("BUDGET_EXHAUSTED", run.stopReason());
                assertFalse(run.stopRequested());
                assertEquals(0, run.failedBatches(), "预算停止不得记为 LLM 异常回退");
                assertNull(job.lastError());
                assertTrue(db.indexJobTraceTokens(job.jobId()) >= 300,
                        "预算判断基于 job 关联 trace 的真实累计");
            } finally {
                executor.shutdownNow();
            }
        }
    }

    /**
     * 管理员充值只清快表：历史 trace 与旧 PARTIAL run 不变；
     * 续跑复用同一 job、跳过已索引片段，只处理剩余片段。
     */
    @Test
    void adminResetKeepsHistoryAndResumeProcessesOnlyRemainingChunks() throws Exception {
        try (StubLlmServer stub = new StubLlmServer()) {
            stub.requestAware().usage(150, 0, 100);
            ExamHelperProperties props = properties(stub.baseUrl(), 1, true, true,
                    400, 200, 120000);
            Db db = openDb(props);
            seedUser(db, "u1", 400);
            seedCourse(db, "c-recharge", "u1");
            seedFile(db, "c-recharge", "d1", "第一章/a.pptx", 2);
            ExecutorService executor = IndexTestSupport.executor();
            String date = LocalDate.now().toString();
            try {
                IndexService first = service(db, props, 120000, executor);
                IndexStartResponse run1 = first.start("c-recharge");
                IndexJobRow partial = awaitTerminal(db, "c-recharge");
                assertEquals("PARTIAL", partial.status());
                assertEquals("QUOTA_EXHAUSTED", partial.stopReason());
                IndexRunRow oldRun = db.getIndexRun(run1.runId());
                long oldFinishedAt = oldRun.finishedAt();
                int tracesBefore = db.listTraces("course:c-recharge").size();
                assertEquals(1, tracesBefore, "首批只产生一条 trace");
                assertEquals(250, db.usedTokensOn("u1", date));

                db.resetDailyUsage("u1", date, System.currentTimeMillis());
                db.updateUserBudget("u1", 1000);
                assertEquals(0, db.usedTokensOn("u1", date), "充值后当日快表归零");
                assertEquals(tracesBefore, db.listTraces("course:c-recharge").size(),
                        "充值不得删除历史 trace");
                IndexRunRow oldAfterReset = db.getIndexRun(run1.runId());
                assertEquals("PARTIAL", oldAfterReset.status(), "历史 PARTIAL run 不得改写");
                assertEquals("QUOTA_EXHAUSTED", oldAfterReset.stopReason());
                assertEquals(oldFinishedAt, oldAfterReset.finishedAt());

                IndexService second = service(db, props, 120000, executor);
                IndexStartResponse run2 = second.start("c-recharge");
                IndexJobRow done = awaitTerminal(db, "c-recharge");

                assertEquals("DONE", done.status());
                assertEquals(run1.jobId(), run2.jobId(), "续跑沿用同一逻辑 job");
                assertEquals(500, done.tokensUsed(), "用量按 job 跨 run 累计");
                assertEquals(tracesBefore + 1, db.listTraces("course:c-recharge").size(),
                        "续跑只新增剩余片段的 trace");
                List<String> bodies = stub.requestBodies();
                assertEquals(2, bodies.size());
                assertTrue(bodies.get(0).contains("d1-c0"));
                assertFalse(bodies.get(1).contains("d1-c0"),
                        "续跑输入不得包含已完成 chunkId");
                assertTrue(bodies.get(1).contains("d1-c1"));

                IndexRunRow resumed = db.getIndexRun(run2.runId());
                assertEquals(1, resumed.startProcessed());
                assertEquals(1, resumed.runProcessed(), "只处理一个剩余片段");
                IndexRunRow oldFinal = db.getIndexRun(run1.runId());
                assertEquals("PARTIAL", oldFinal.status());
                assertEquals("QUOTA_EXHAUSTED", oldFinal.stopReason());
            } finally {
                executor.shutdownNow();
            }
        }
    }

    /**
     * 桩屏障让两个索引批次同时在途：A 的用户停止与预算达成同时逼近，
     * B 越过最后批次边界自然完成；断言 A 只保留首个用户原因，B 不带停止原因。
     */
    @Test
    void barrierRaceKeepsFirstCandidateAndNaturalDoneSeparate() throws Exception {
        try (StubLlmServer stub = new StubLlmServer()) {
            stub.requestAware().usage(150, 0, 100);
            stub.barrier(2);
            stub.delayMs(800);
            ExamHelperProperties props = properties(stub.baseUrl(), 1, true, true,
                    1000, 200, 120000);
            Db db = openDb(props);
            seedUser(db, "u1", 1000);
            seedCourse(db, "c-race-a", "u1");
            seedCourse(db, "c-race-b", "u1");
            seedFile(db, "c-race-a", "a1", "第一章/a.pptx", 2);
            seedFile(db, "c-race-b", "b1", "第一章/b.pptx", 1);
            ExecutorService executor = IndexTestSupport.executor();
            try {
                int baseCalls = stub.calls();
                // A 的 job 预算为 250，首批 250 后即达阈值，与用户停止同时逼近。
                IndexService serviceA = service(db, props, 250, executor);
                IndexService serviceB = service(db, props, 120000, executor);
                serviceA.start("c-race-a");
                serviceB.start("c-race-b");

                long deadline = System.currentTimeMillis() + 30_000;
                while (System.currentTimeMillis() < deadline
                        && stub.calls() < baseCalls + 2) {
                    IndexTestSupport.sleep(20);
                }
                assertEquals(baseCalls + 2, stub.calls(), "两个索引批次必须同时在途");

                String runA = db.currentIndexJob("c-race-a").currentRunId();
                ControlResult accepted = new StopReasonArbiter(db)
                        .requestIndexStop(runA, StopReason.USER_STOPPED);
                assertEquals(ControlResult.ACCEPTED, accepted, "在途停止必须首个被接受");

                IndexJobRow a = awaitTerminal(db, "c-race-a");
                IndexJobRow b = awaitTerminal(db, "c-race-b");

                assertEquals("PARTIAL", a.status());
                assertEquals("USER_STOPPED", a.stopReason(), "用户候选是唯一胜出原因");
                assertEquals(250, a.tokensUsed(), "首批真实用量保留");
                assertEquals(1, db.indexedChunkIds("c-race-a").size());
                assertEquals(1, db.listTraces("course:c-race-a").size());

                assertEquals("DONE", b.status(), "越过最后边界的课程自然完成");
                assertNull(b.stopReason(), "DONE 不得携带停止原因");
                assertEquals(1, db.indexedChunkIds("c-race-b").size());
                assertEquals(baseCalls + 2, stub.calls(), "停止后不得新增索引调用");
            } finally {
                executor.shutdownNow();
            }
        }
    }

    private ExamHelperProperties properties(String baseUrl, int batchSize, boolean quotaEnabled,
                                            boolean authEnabled, int dailyLimit, int minRequired,
                                            int generationBudget) {
        return new ExamHelperProperties(
                dir.toString(), "",
                new ExamHelperProperties.Llm(baseUrl, "test-key", "flash", "pro",
                        5, "false", 1),
                new ExamHelperProperties.Index(batchSize, 3, "auto", 1024),
                new ExamHelperProperties.Plan(4000, "standard", 30),
                new ExamHelperProperties.Retrieve(8),
                new ExamHelperProperties.Write(1024, 12000),
                new ExamHelperProperties.Review(false, 0, 400, ""),
                new ExamHelperProperties.Quota(quotaEnabled, generationBudget, dailyLimit,
                        minRequired),
                new ExamHelperProperties.Baseline(0.7, 0.7),
                new ExamHelperProperties.Auth(authEnabled, 168, 5, 15, "admin", "", 1000,
                        false, false),
                new ExamHelperProperties.Invite(8, 0, 10, false));
    }

    private Db openDb(ExamHelperProperties props) {
        Db db = new Db(props);
        db.init();
        return db;
    }

    private static void seedUser(Db db, String userId, long dailyBudget) {
        long now = System.currentTimeMillis();
        db.insertUser(new UserRow(userId, userId, "额度用户", "", "USER", "ACTIVE",
                dailyBudget, 0, null, now, null, null, 0, null));
    }

    private static void seedCourse(Db db, String courseId, String ownerId) {
        db.insertCourse(new Course(courseId, "测试课程-" + courseId, "HARD",
                System.currentTimeMillis()), ownerId);
    }

    private static IndexService service(Db db, ExamHelperProperties props, int budget,
                                        ExecutorService executor) {
        return new IndexService(new ChunkIndexer(db, new LlmClient(props, db), props),
                new KnowledgeMapBuilder(db), new ExamBlueprintBuilder(db),
                new IndexProductValidator(db), db, new QuotaService(db, props),
                new IndexBudgetProperties(budget), new StopReasonArbiter(db),
                new IndexExecutionRegistry(), new IndexSnapshotStore(db), executor);
    }
}