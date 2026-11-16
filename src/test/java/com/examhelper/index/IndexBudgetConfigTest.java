package com.examhelper.index;

import static com.examhelper.index.IndexTestSupport.awaitTerminal;
import static com.examhelper.index.IndexTestSupport.seedFile;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.examhelper.billing.QuotaService;
import com.examhelper.billing.StopReasonArbiter;
import com.examhelper.config.ExamHelperProperties;
import com.examhelper.config.IndexBudgetProperties;
import com.examhelper.llm.LlmClient;
import com.examhelper.model.Models.Course;
import com.examhelper.model.Models.IndexJobRow;
import com.examhelper.model.Models.IndexRunRow;
import com.examhelper.model.Models.UserRow;
import com.examhelper.store.Db;
import com.examhelper.support.StubLlmServer;
import com.examhelper.web.ApiException;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;

/** 索引预算独立配置：默认值、0 关闭、跨 run 累计与续跑准入。 */
class IndexBudgetConfigTest {

    @TempDir
    Path dir;

    @Test
    void bindsDefaultZeroAndCustomThreshold() throws Exception {
        assertEquals(120000, bind(), "未配置时默认 120000");
        assertEquals(0, bind("examhelper.index.task-token-budget=0"),
                "0 表示关闭索引预算熔断");
        assertEquals(5000, bind("examhelper.index.task-token-budget=5000"),
                "索引预算读取独立配置键");
    }

    @Test
    void zeroDisablesIndexBudgetAndAllowsDone() throws Exception {
        try (StubLlmServer stub = new StubLlmServer()) {
            stub.requestAware().usage(5000, 0, 5000);
            ExamHelperProperties props = properties(stub.baseUrl(), 1, false, false,
                    200000, 200, 120000);
            Db db = openDb(props);
            seedCourse(db, "c-off", null);
            seedFile(db, "c-off", "d1", "a.pptx", 2);
            ExecutorService executor = IndexTestSupport.executor();
            try {
                IndexService service = service(db, props, 0, executor);
                service.start("c-off");
                IndexJobRow job = awaitTerminal(db, "c-off");

                assertEquals("DONE", job.status(), "0 关闭后不得因用量伪造预算停止");
                assertNull(job.stopReason());
                assertEquals(2, job.processedChunks());
                assertEquals(20000, job.tokensUsed(), "关闭熔断仍要如实累计用量");
                assertEquals(0, job.tokenBudget(), "关闭时快照记录 0");
                assertEquals(2, stub.calls());
            } finally {
                executor.shutdownNow();
            }
        }
    }

    @Test
    void raisingThresholdAllowsResumeWithoutResettingAccumulatedUsage() throws Exception {
        try (StubLlmServer stub = new StubLlmServer()) {
            stub.requestAware().usage(100, 0, 50);
            ExamHelperProperties props = properties(stub.baseUrl(), 1, false, false,
                    200000, 200, 120000);
            Db db = openDb(props);
            seedCourse(db, "c-raise", null);
            seedFile(db, "c-raise", "d1", "a.pptx", 3);
            ExecutorService executor = IndexTestSupport.executor();
            try {
                IndexService first = service(db, props, 200, executor);
                first.start("c-raise");
                IndexJobRow stopped = awaitTerminal(db, "c-raise");
                assertEquals("PARTIAL", stopped.status());
                assertEquals("BUDGET_EXHAUSTED", stopped.stopReason());
                assertEquals(300, stopped.tokensUsed());
                String oldRunId = stopped.currentRunId();
                IndexRunRow oldRun = db.getIndexRun(oldRunId);
                assertEquals(2, oldRun.runProcessed());

                IndexService second = service(db, props, 1000, executor);
                second.start("c-raise");
                IndexJobRow done = awaitTerminal(db, "c-raise");

                assertEquals("DONE", done.status(), "调大阈值后允许续跑");
                assertEquals(stopped.jobId(), done.jobId(), "续跑沿用同一逻辑 job");
                assertEquals(450, done.tokensUsed(), "新建 run 不得清零 job 累计用量");
                assertEquals(1000, done.tokenBudget(), "续跑准入写入当前阈值快照");
                assertEquals(3, done.processedChunks());
                assertEquals(3, stub.calls());

                IndexRunRow resumed = db.getIndexRun(done.currentRunId());
                assertEquals(oldRunId, resumed.resumedFromRunId());
                assertEquals(2, resumed.startProcessed());
                assertEquals(2, db.nextIndexRunSeq(done.jobId()) - 1);

                IndexRunRow oldAfter = db.getIndexRun(oldRunId);
                assertEquals("PARTIAL", oldAfter.status(), "旧 run 终态不得改写");
                assertEquals("BUDGET_EXHAUSTED", oldAfter.stopReason(), "旧原因不得改写");
            } finally {
                executor.shutdownNow();
            }
        }
    }

    @Test
    void reachedThresholdRejectsResumeWithoutCreatingEmptyRun() throws Exception {
        try (StubLlmServer stub = new StubLlmServer()) {
            stub.requestAware().usage(100, 0, 50);
            ExamHelperProperties props = properties(stub.baseUrl(), 1, false, false,
                    200000, 200, 120000);
            Db db = openDb(props);
            seedCourse(db, "c-blocked", null);
            seedFile(db, "c-blocked", "d1", "a.pptx", 3);
            ExecutorService executor = IndexTestSupport.executor();
            try {
                IndexService first = service(db, props, 200, executor);
                first.start("c-blocked");
                IndexJobRow stopped = awaitTerminal(db, "c-blocked");
                String jobId = stopped.jobId();
                String runId = stopped.currentRunId();
                int callsBefore = stub.calls();

                IndexService second = service(db, props, 200, executor);
                ApiException error = assertThrows(ApiException.class,
                        () -> second.start("c-blocked"));
                assertEquals(409, error.status());
                assertEquals("INDEX_BUDGET_EXHAUSTED", error.code());

                IndexJobRow after = db.currentIndexJob("c-blocked");
                assertEquals("PARTIAL", after.status(), "拒绝续跑不得改写原 PARTIAL");
                assertEquals("BUDGET_EXHAUSTED", after.stopReason());
                assertEquals(300, after.tokensUsed());
                assertEquals(runId, after.currentRunId(), "不得创建空调用 run");
                assertEquals(2, db.nextIndexRunSeq(jobId), "run 序号不得增加");
                assertNull(db.runningIndexRun(jobId));
                assertEquals(callsBefore, stub.calls(), "拒绝续跑不得发起 LLM 调用");
            } finally {
                executor.shutdownNow();
            }
        }
    }

    @Test
    void generationBudgetConfigurationDoesNotDriveIndexBudget() throws Exception {
        try (StubLlmServer stub = new StubLlmServer()) {
            stub.requestAware().usage(100, 0, 50);
            ExamHelperProperties props = properties(stub.baseUrl(), 1, true, true,
                    1_000_000, 200, 1);
            Db db = openDb(props);
            seedUser(db, "u1", 1_000_000);
            seedCourse(db, "c-independent", "u1");
            seedFile(db, "c-independent", "d1", "a.pptx", 2);
            ExecutorService executor = IndexTestSupport.executor();
            try {
                IndexService service = service(db, props, 1000, executor);
                service.start("c-independent");
                IndexJobRow job = awaitTerminal(db, "c-independent");

                assertEquals("DONE", job.status(),
                        "生成侧 taskTokenBudget=1 不得参与索引预算判断");
                assertNull(job.stopReason());
                assertEquals(1000, job.tokenBudget());
                assertEquals(300, job.tokensUsed());
            } finally {
                executor.shutdownNow();
            }
        }
    }

    @Test
    void indexBudgetRejectsWhenGenerationBudgetIsLarge() throws Exception {
        try (StubLlmServer stub = new StubLlmServer()) {
            stub.requestAware().usage(100, 0, 50);
            ExamHelperProperties props = properties(stub.baseUrl(), 1, true, true,
                    1_000_000, 200, 120000);
            Db db = openDb(props);
            seedUser(db, "u1", 1_000_000);
            seedCourse(db, "c-index-budget", "u1");
            seedFile(db, "c-index-budget", "d1", "a.pptx", 2);
            ExecutorService executor = IndexTestSupport.executor();
            try {
                IndexService service = service(db, props, 100, executor);
                service.start("c-index-budget");
                IndexJobRow job = awaitTerminal(db, "c-index-budget");

                assertEquals("PARTIAL", job.status());
                assertEquals("BUDGET_EXHAUSTED", job.stopReason(),
                        "索引预算必须使用自己的独立阈值");
                assertEquals(100, job.tokenBudget());
                assertEquals(150, job.tokensUsed());
                assertEquals(1, stub.calls());
            } finally {
                executor.shutdownNow();
            }
        }
    }

    private static int bind(String... overrides) throws Exception {
        MockEnvironment env = new MockEnvironment();
        new YamlPropertySourceLoader()
                .load("application.yml", new ClassPathResource("application.yml"))
                .forEach(env.getPropertySources()::addLast);
        env.setConversionService(new ApplicationConversionService());
        for (String override : overrides) {
            int split = override.indexOf('=');
            env.setProperty(override.substring(0, split), override.substring(split + 1));
        }
        IndexBudgetProperties props = Binder.get(env).bind("examhelper.index",
                Bindable.of(IndexBudgetProperties.class))
                .orElseThrow(() -> new AssertionError("索引预算配置应可绑定"));
        return props.taskTokenBudget();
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