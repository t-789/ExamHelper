package com.examhelper.index;

import static com.examhelper.index.IndexTestSupport.awaitTerminal;
import static com.examhelper.index.IndexTestSupport.seedCourse;
import static com.examhelper.index.IndexTestSupport.seedFile;
import static com.examhelper.index.IndexTestSupport.sleep;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.examhelper.config.AppConfig;
import com.examhelper.config.ExamHelperProperties;
import com.examhelper.llm.LlmClient;
import com.examhelper.model.DomainEnums.ControlResult;
import com.examhelper.model.Models.Course;
import com.examhelper.model.Models.IndexJobRow;
import com.examhelper.model.Models.IndexRunRow;
import com.examhelper.model.Models.UserRow;
import com.examhelper.store.Db;
import com.examhelper.support.StubLlmServer;
import com.examhelper.web.ApiException;
import com.examhelper.web.dto.IndexStartResponse;
import com.examhelper.web.dto.IndexStatusResponse;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 多课程有界并行：桩屏障证明 A/B/C 同时在途、第四路快速失败、
 * 跨课程中断/额度互不影响，共享日额度按真实 trace 增量累计。
 */
class IndexConcurrencyTest {

    private static final long TIMEOUT_MS = 10_000;

    @TempDir
    Path dir;

    @Test
    void invalidConcurrencyFallsBackToDefault() {
        ExamHelperProperties properties = props(dir, 1, 0, "http://127.0.0.1:1/v1",
                false, 200000, 1);
        assertEquals(AppConfig.DEFAULT_INDEX_CONCURRENCY,
                AppConfig.resolveIndexConcurrency(properties));
    }

    @Test
    void threeCoursesRunTrulyInParallelAndFourthFailsFast() throws Exception {
        try (StubLlmServer stub = new StubLlmServer()) {
            stub.barrier(3, 5000).delayMs(800).usage(100, 0, 20);
            ExamHelperProperties properties = props(dir, 1, 3, stub.baseUrl(),
                    false, 200000, 1);
            Db db = IndexTestSupport.openDb(dir, 1);
            for (String courseId : List.of("A", "B", "C", "D")) {
                seedCourse(db, courseId);
                seedFile(db, courseId, "d-" + courseId, courseId + ".pptx", 1);
            }
            ThreadPoolExecutor executor = boundedExecutor(3);
            IndexService service = service(db, properties, executor);
            ExecutorService callers = Executors.newFixedThreadPool(3);
            try {
                List<Future<IndexStartResponse>> futures = new ArrayList<>();
                for (String courseId : List.of("A", "B", "C")) {
                    futures.add(callers.submit(() -> service.start(courseId)));
                }
                List<IndexStartResponse> started = new ArrayList<>();
                for (Future<IndexStartResponse> future : futures) {
                    started.add(future.get(5, TimeUnit.SECONDS));
                }

                // 屏障只有在三个 Indexer 请求同时在途时才会放行；串行执行必然超时。
                await("三个索引请求必须同时在途", 6000, () -> stub.maxConcurrent() >= 3);
                assertEquals(0, stub.barrierTimeouts(), "串行实现会让桩屏障超时");
                assertEquals(3, service.activeIndexCount());
                assertEquals(3, service.indexConcurrency());
                assertEquals(0, service.indexQueueCount());

                ApiException rejected = assertThrows(ApiException.class,
                        () -> service.start("D"));
                assertEquals(429, rejected.status());
                assertEquals("INDEX_CAPACITY_EXCEEDED", rejected.code());
                assertEquals(3, rejected.extra().get("indexConcurrency"));
                assertEquals(0, rejected.extra().get("indexQueueCount"));
                assertTrue(rejected.extra().containsKey("retryAfterSeconds"));
                assertNull(db.currentIndexJob("D"), "容量拒绝不得创建 RUNNING 记录");

                for (String courseId : List.of("A", "B", "C")) {
                    assertEquals("DONE", awaitTerminal(db, courseId).status());
                }
                assertNotEquals(started.get(0).jobId(), started.get(1).jobId());
                assertNotEquals(started.get(1).jobId(), started.get(2).jobId());
                assertNotEquals(started.get(0).runId(), started.get(2).runId());
                for (String courseId : List.of("A", "B", "C")) {
                    IndexJobRow job = db.currentIndexJob(courseId);
                    assertEquals(1, job.processedChunks(), "各课程进度独立推进");
                    assertNull(job.stopReason());
                }

                // 许可释放后可再次进入，且不依赖任何排队语义。
                stub.barrier(1);
                assertEquals(IndexStartResponse.class,
                        service.start("D").getClass());
                assertEquals("DONE", awaitTerminal(db, "D").status());
            } finally {
                callers.shutdownNow();
                executor.shutdownNow();
            }
        }
    }

    @Test
    void interruptingCourseADoesNotAffectBAndC() throws Exception {
        try (StubLlmServer stub = new StubLlmServer()) {
            stub.delayMs(400).usage(50, 0, 10);
            ExamHelperProperties properties = props(dir, 1, 3, stub.baseUrl(),
                    false, 200000, 1);
            Db db = IndexTestSupport.openDb(dir, 1);
            for (String courseId : List.of("A", "B", "C")) {
                seedCourse(db, courseId);
                seedFile(db, courseId, "d-" + courseId, courseId + ".pptx", 4);
            }
            ThreadPoolExecutor executor = boundedExecutor(3);
            IndexService service = service(db, properties, executor);
            ExecutorService callers = Executors.newFixedThreadPool(3);
            try {
                List<Future<IndexStartResponse>> futures = new ArrayList<>();
                for (String courseId : List.of("A", "B", "C")) {
                    futures.add(callers.submit(() -> service.start(courseId)));
                }
                IndexStartResponse a = futures.get(0).get(5, TimeUnit.SECONDS);
                IndexStartResponse b = futures.get(1).get(5, TimeUnit.SECONDS);
                IndexStartResponse c = futures.get(2).get(5, TimeUnit.SECONDS);
                await("A/B/C 必须同时在途", 6000, () -> stub.maxConcurrent() >= 3);

                IndexStatusResponse stop = service.stop("A");
                assertEquals(ControlResult.ACCEPTED, stop.controlResult());

                IndexJobRow terminalA = awaitTerminal(db, "A");
                assertEquals("PARTIAL", terminalA.status());
                assertEquals("USER_STOPPED", terminalA.stopReason());
                assertTrue(terminalA.processedChunks() < 4, "A 只应完成部分批次");
                assertEquals("PARTIAL",
                        db.getIndexRun(a.runId()).status());

                // 至少两个 1 秒周期：B/C 继续推进或按自身原因到达终态。
                int beforeB = runProcessed(db, b.jobId());
                int beforeC = runProcessed(db, c.jobId());
                sleep(1000);
                IndexJobRow bMid = db.currentIndexJob("B");
                IndexJobRow cMid = db.currentIndexJob("C");
                assertTrue(runProcessed(db, b.jobId()) > beforeB
                                || !"RUNNING".equals(bMid.status()),
                        "B 必须在两个周期内继续推进或完成");
                assertTrue(runProcessed(db, c.jobId()) > beforeC
                                || !"RUNNING".equals(cMid.status()),
                        "C 必须在两个周期内继续推进或完成");
                sleep(1000);

                for (String courseId : List.of("B", "C")) {
                    IndexJobRow job = awaitTerminal(db, courseId);
                    assertEquals("DONE", job.status(), courseId + " 不得被 A 的用户停止影响");
                    assertNull(job.stopReason(), courseId + " 不得带用户停止原因");
                    assertEquals(2, db.nextIndexRunSeq(job.jobId()),
                            courseId + " 不得重启或创建新 run");
                    assertEquals(4, job.processedChunks());
                }
                assertEquals(b.runId(), db.currentIndexJob("B").currentRunId());
                assertEquals(c.runId(), db.currentIndexJob("C").currentRunId());
                assertFalse(service.activeIndexCount() > 0, "终态后执行体必须释放");
            } finally {
                callers.shutdownNow();
                executor.shutdownNow();
            }
        }
    }

    @Test
    void sameUserConcurrentIndexesSumUsageWithoutOverwrite() throws Exception {
        try (StubLlmServer stub = new StubLlmServer()) {
            stub.usageSequence(new int[]{100, 0, 20}, new int[]{250, 0, 30});
            ExamHelperProperties properties = props(dir, 10, 3, stub.baseUrl(),
                    true, 200000, 1);
            Db db = IndexTestSupport.openDb(dir, 10);
            seedUser(db, "u1");
            seedOwnedCourse(db, "A", "u1");
            seedOwnedCourse(db, "B", "u1");
            ThreadPoolExecutor executor = boundedExecutor(3);
            IndexService service = service(db, properties, executor);
            try {
                startConcurrently(service, "A", "B");
                assertEquals("DONE", awaitTerminal(db, "A").status());
                assertEquals("DONE", awaitTerminal(db, "B").status());

                String date = LocalDate.now().toString();
                assertEquals(400, db.usedTokensOn("u1", date),
                        "并发写入必须增量累加，不能后写覆盖先写");
                assertEquals(400, db.totalTokensByUser("u1"),
                        "日额度快表必须等于成功 trace 总和");

                stub.usageSequence(new int[]{500, 0, 50});
                seedUser(db, "u2");
                seedOwnedCourse(db, "C", "u2");
                service.start("C");
                assertEquals("DONE", awaitTerminal(db, "C").status());
                assertEquals(550, db.usedTokensOn("u2", date), "另一用户独立累计");
                assertEquals(550, db.totalTokensByUser("u2"));
                assertEquals(400, db.usedTokensOn("u1", date), "C 不得串入 u1 的用量");
                assertEquals(3, stub.calls());
            } finally {
                executor.shutdownNow();
            }
        }
    }

    @Test
    void parallelQuotaExhaustionStopsEachCourseAtItsOwnCheckpoint() throws Exception {
        try (StubLlmServer stub = new StubLlmServer()) {
            stub.usage(100, 0, 0);
            ExamHelperProperties properties = props(dir, 1, 3, stub.baseUrl(),
                    true, 100, 1);
            Db db = IndexTestSupport.openDb(dir, 1);
            seedUser(db, "u1");
            seedOwnedCourse(db, "A", "u1", 2);
            seedOwnedCourse(db, "B", "u1", 2);
            ThreadPoolExecutor executor = boundedExecutor(3);
            IndexService service = service(db, properties, executor);
            try {
                startConcurrently(service, "A", "B");
                IndexJobRow a = awaitTerminal(db, "A");
                IndexJobRow b = awaitTerminal(db, "B");

                for (IndexJobRow job : List.of(a, b)) {
                    assertEquals("PARTIAL", job.status());
                    assertEquals("QUOTA_EXHAUSTED", job.stopReason(),
                            "各自检查点先发现额度耗尽，原因必须唯一");
                    assertEquals(1, job.processedChunks(), "额度耗尽后不得发起下一批");
                    assertEquals(100, db.indexJobTraceTokens(job.jobId()),
                            "只累计实际发生的调用");
                }
                String date = LocalDate.now().toString();
                assertEquals(200, db.usedTokensOn("u1", date),
                        "并行在途的真实用量都必须保留");
                assertEquals(200, db.totalTokensByUser("u1"));
                assertEquals(2, stub.calls());
            } finally {
                executor.shutdownNow();
            }
        }
    }

    @Test
    void manyCallersConcurrentlyOnlyAdmitOneCurrentJobAndRunningRun() throws Exception {
        Db db = IndexTestSupport.openDb(dir, 10);
        String courseId = "c-multitab";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d-multitab", "multitab.pptx", 1);
        ExamHelperProperties properties = props(dir, 10, 6, "http://127.0.0.1:1/v1",
                false, 200000, 1);
        IndexExecutionRegistry registry = new IndexExecutionRegistry();
        IndexTestSupport.BlockingIndexer indexer = new IndexTestSupport.BlockingIndexer(
                db, new LlmClient(properties, db), properties, 1);
        ThreadPoolExecutor executor = boundedExecutor(6);
        ExecutorService callers = Executors.newFixedThreadPool(6);
        IndexService service = IndexTestSupport.service(db, properties, executor, indexer,
                registry, new IndexSnapshotStore(db));
        CountDownLatch releaseTogether = new CountDownLatch(1);
        try {
            List<Future<Object>> futures = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                futures.add(callers.submit(() -> {
                    releaseTogether.await(5, TimeUnit.SECONDS);
                    try {
                        return service.start(courseId);
                    } catch (ApiException e) {
                        return e;
                    }
                }));
            }
            releaseTogether.countDown();
            int accepted = 0;
            int rejected = 0;
            for (Future<Object> future : futures) {
                Object result = future.get(5, TimeUnit.SECONDS);
                if (result instanceof IndexStartResponse) {
                    accepted++;
                    continue;
                }
                ApiException conflict = (ApiException) result;
                rejected++;
                assertEquals(409, conflict.status(), "并发请求只能得到 409");
                assertTrue(List.of("INDEX_RUNNING", "INDEX_STOPPING").contains(conflict.code()),
                        "其余请求必须是 INDEX_RUNNING/INDEX_STOPPING，实际 " + conflict.code());
            }
            assertEquals(1, accepted, "多个标签页只能有一个获得准入");
            assertEquals(5, rejected, "其余标签页全部拒绝且不排队");
            assertEquals(1, sqlCount("SELECT COUNT(*) FROM index_job "
                    + "WHERE course_id='" + courseId + "' AND is_current=1"),
                    "当前 job 必须唯一");
            assertEquals(1, sqlCount("SELECT COUNT(*) FROM index_job WHERE course_id='"
                    + courseId + "'"), "并发请求不得创建第二个 job");
            assertEquals(1, sqlCount("SELECT COUNT(*) FROM index_run r JOIN index_job j "
                    + "ON j.job_id=r.job_id WHERE j.course_id='" + courseId
                    + "' AND r.status='RUNNING'"), "同一课程只允许一个 RUNNING run");
            assertEquals(1, sqlCount("SELECT COUNT(*) FROM index_run r JOIN index_job j "
                    + "ON j.job_id=r.job_id WHERE j.course_id='" + courseId + "'"),
                    "并发请求不得创建第二条 run");

            indexer.release.countDown();
            IndexJobRow terminal = awaitTerminal(db, courseId);
            assertEquals(1, sqlCount("SELECT COUNT(*) FROM index_run r JOIN index_job j "
                    + "ON j.job_id=r.job_id WHERE j.course_id='" + courseId + "'"),
                    "收尾后 run 数仍不得增加");
            assertNotNull(terminal.currentRunId());
        } finally {
            indexer.release.countDown();
            callers.shutdownNow();
            executor.shutdownNow();
        }
    }

    @Test
    void startWhileStopCandidateUnfinishedIsRejectedWithoutNewRun() throws Exception {
        Db db = IndexTestSupport.openDb(dir, 10);
        String courseId = "c-stop-pending";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d-stop", "stop.pptx", 2);
        ExamHelperProperties properties = props(dir, 10, 3, "http://127.0.0.1:1/v1",
                false, 200000, 1);
        IndexExecutionRegistry registry = new IndexExecutionRegistry();
        IndexTestSupport.BlockingIndexer indexer = new IndexTestSupport.BlockingIndexer(
                db, new LlmClient(properties, db), properties, 2);
        ThreadPoolExecutor executor = boundedExecutor(3);
        IndexService service = IndexTestSupport.service(db, properties, executor, indexer,
                registry, new IndexSnapshotStore(db));
        try {
            IndexStartResponse started = service.start(courseId);
            assertTrue(indexer.entered.await(5, TimeUnit.SECONDS), "索引批必须已在途");
            IndexStatusResponse stop = service.stop(courseId);
            assertEquals(com.examhelper.model.DomainEnums.ControlResult.ACCEPTED,
                    stop.controlResult());
            assertEquals("USER_STOPPED", db.pendingIndexStopReason(started.runId()));
            assertEquals(2, db.nextIndexRunSeq(started.jobId()), "停止候选前只有一条 run");

            ApiException conflict = assertThrows(ApiException.class,
                    () -> service.start(courseId));
            assertEquals(409, conflict.status());
            assertTrue(List.of("INDEX_RUNNING", "INDEX_STOPPING").contains(conflict.code()),
                    "候选未收尾时必须拒绝继续索引，实际 " + conflict.code());
            assertEquals(2, db.nextIndexRunSeq(started.jobId()),
                    "被拒绝的继续请求不得创建新 run");
            assertEquals(1, sqlCount("SELECT COUNT(*) FROM index_run WHERE job_id='"
                    + started.jobId() + "'"));

            indexer.release.countDown();
            IndexJobRow terminal = awaitTerminal(db, courseId);
            assertEquals("PARTIAL", terminal.status());
            assertEquals("USER_STOPPED", terminal.stopReason());
            assertEquals(2, db.nextIndexRunSeq(started.jobId()), "收尾后仍不得多出 run");
        } finally {
            indexer.release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void terminalBoundariesKeepFirstWriterAndNeverOverwriteWinner() throws Exception {
        Db db = IndexTestSupport.openDb(dir, 10);
        long now = System.currentTimeMillis();

        seedRunningJob(db, "c-race-done", "job-done", "run-done");
        assertTrue(db.finishIndex("run-done", "job-done", "DONE", "DONE", null, null,
                1, 1, 1, 0, 1, 0, 0, 0, 1, true, now));
        assertEquals(0, db.requestIndexStop("run-done", "USER_STOPPED", now + 1),
                "DONE 后不得再写入停止候选");
        assertFalse(db.finishIndex("run-done", "job-done", "PARTIAL", "STOPPED",
                "USER_STOPPED", null, 1, 1, 1, 0, 1, 0, 0, 0, 1, false, now + 2),
                "后到的终态更新必须失败");
        assertTerminal(db, "job-done", "DONE", null, true);

        seedRunningJob(db, "c-race-quota", "job-quota", "run-quota");
        assertEquals(1, db.requestIndexStopCandidate("run-quota", "QUOTA_EXHAUSTED",
                false, now));
        assertEquals(0, db.requestIndexStop("run-quota", "USER_STOPPED", now + 1),
                "首个候选必须是唯一候选");
        assertTrue(db.finishIndex("run-quota", "job-quota", "DONE", "DONE", null, null,
                1, 1, 1, 0, 1, 0, 0, 0, 1, true, now + 2));
        assertTerminal(db, "job-quota", "PARTIAL", "QUOTA_EXHAUSTED", false);
        assertEquals("PARTIAL", db.getIndexRun("run-quota").status());
        assertEquals("QUOTA_EXHAUSTED", db.getIndexRun("run-quota").stopReason());

        seedRunningJob(db, "c-race-budget", "job-budget", "run-budget");
        assertEquals(1, db.requestIndexStopCandidate("run-budget", "BUDGET_EXHAUSTED",
                false, now));
        assertEquals(0, db.requestIndexStopCandidate("run-budget", "QUOTA_EXHAUSTED",
                false, now + 1), "额度候选不得覆盖已形成的预算候选");
        assertTrue(db.finishIndex("run-budget", "job-budget", "FAILED", "FAILED", null,
                "INDEX_FAILED", 1, 1, 1, 0, 1, 0, 0, 0, 1, false, now + 2));
        assertTerminal(db, "job-budget", "PARTIAL", "BUDGET_EXHAUSTED", false);

        seedRunningJob(db, "c-race-failed", "job-failed", "run-failed");
        assertTrue(db.finishIndex("run-failed", "job-failed", "FAILED", "FAILED", null,
                "INDEX_FAILED", 1, 1, 1, 0, 1, 0, 0, 0, 1, false, now));
        assertEquals(0, db.requestIndexStop("run-failed", "USER_STOPPED", now + 1),
                "FAILED 后不得补写停止候选");
        assertFalse(db.finishIndex("run-failed", "job-failed", "PARTIAL", "STOPPED",
                "USER_STOPPED", null, 1, 1, 1, 0, 1, 0, 0, 0, 1, false, now + 2));
        assertTerminal(db, "job-failed", "FAILED", null, false);
    }

    private void seedRunningJob(Db db, String courseId, String jobId, String runId) {
        seedCourse(db, courseId);
        seedFile(db, courseId, "d-" + courseId, courseId + ".pptx", 1);
        long now = System.currentTimeMillis();
        db.createIndexJob(jobId, courseId, null, 1, 0, 1, 0, 120000, "llm", now);
        db.createIndexRun(runId, jobId, 1, null, 0, now);
        db.markIndexJobCurrentRun(jobId, runId, now);
    }

    private void assertTerminal(Db db, String jobId, String status, String stopReason,
                                boolean mapComplete) {
        IndexJobRow job = db.getIndexJob(jobId);
        assertEquals(status, job.status());
        assertEquals(stopReason, job.stopReason(), "停止原因必须唯一且不得被后到者覆盖");
        assertEquals(mapComplete, job.mapComplete(), "mapComplete 只在无候选的自然完成时成立");
    }

    private int sqlCount(String sql) throws Exception {
        return Integer.parseInt(IndexTestSupport.queryString(dir, sql));
    }

    private IndexService service(Db db, ExamHelperProperties properties,
                                 ThreadPoolExecutor executor) {
        return IndexTestSupport.service(db, properties, executor,
                new ChunkIndexer(db, new LlmClient(properties, db), properties),
                new IndexExecutionRegistry(), new IndexSnapshotStore(db));
    }

    private static void startConcurrently(IndexService service, String... courseIds)
            throws Exception {
        ExecutorService callers = Executors.newFixedThreadPool(courseIds.length);
        try {
            List<Future<IndexStartResponse>> futures = new ArrayList<>();
            for (String courseId : courseIds) {
                futures.add(callers.submit(() -> service.start(courseId)));
            }
            for (Future<IndexStartResponse> future : futures) {
                assertNotNull(future.get(5, TimeUnit.SECONDS));
            }
        } finally {
            callers.shutdownNow();
        }
    }

    private static int runProcessed(Db db, String jobId) {
        IndexJobRow job = db.getIndexJob(jobId);
        if (job == null || job.currentRunId() == null) {
            return 0;
        }
        IndexRunRow run = db.getIndexRun(job.currentRunId());
        return run == null ? 0 : run.runProcessed();
    }

    private static ThreadPoolExecutor boundedExecutor(int concurrency) {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(concurrency, concurrency,
                0L, TimeUnit.MILLISECONDS, new SynchronousQueue<>(), r -> {
                    Thread t = new Thread(r, "test-index");
                    t.setDaemon(true);
                    return t;
                }, new ThreadPoolExecutor.AbortPolicy());
        executor.prestartAllCoreThreads();
        return executor;
    }

    private static void await(String message, long timeoutMs, BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            sleep(20);
        }
        fail(message);
    }

    private static void seedUser(Db db, String userId) {
        db.insertUser(new UserRow(userId, userId, "并行用户", "hash", "USER", "ACTIVE",
                0, 0, null, System.currentTimeMillis(), null, null, 0, null));
    }

    private static void seedOwnedCourse(Db db, String courseId, String ownerId) {
        seedOwnedCourse(db, courseId, ownerId, 1);
    }

    private static void seedOwnedCourse(Db db, String courseId, String ownerId, int chunks) {
        db.insertCourse(new Course(courseId, "并行课程-" + courseId, "HARD",
                System.currentTimeMillis()), ownerId);
        seedFile(db, courseId, "d-" + courseId, courseId + ".pptx", chunks);
    }

    private static ExamHelperProperties props(Path dir, int batchSize, int concurrency,
                                              String baseUrl, boolean quotaEnabled,
                                              int dailyLimit, int minRequired) {
        return new ExamHelperProperties(
                dir.toString(), "",
                new ExamHelperProperties.Llm(baseUrl, "test-key", "flash", "pro",
                        10, "false", 1),
                new ExamHelperProperties.Index(batchSize, concurrency, "auto", 1024),
                new ExamHelperProperties.Plan(4000, "standard", 30),
                new ExamHelperProperties.Retrieve(8),
                new ExamHelperProperties.Write(1024, 12000),
                new ExamHelperProperties.Review(false, 0, 400, ""),
                new ExamHelperProperties.Quota(quotaEnabled, 120000, dailyLimit, minRequired, 2000000),
                new ExamHelperProperties.Baseline(0.7, 0.7),
                new ExamHelperProperties.Auth(true, 168, 5, 15, "admin", "", 1000,
                        false, false),
                new ExamHelperProperties.Invite(8, 0, 10, false));
    }
}