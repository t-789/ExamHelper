package com.examhelper.index;

import static com.examhelper.index.IndexTestSupport.awaitTerminal;
import static com.examhelper.index.IndexTestSupport.openDb;
import static com.examhelper.index.IndexTestSupport.props;
import static com.examhelper.index.IndexTestSupport.seedCourse;
import static com.examhelper.index.IndexTestSupport.seedFile;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.config.ExamHelperProperties;
import com.examhelper.llm.LlmClient;
import com.examhelper.model.Models.IndexJobRow;
import com.examhelper.model.Models.IndexRunRow;
import com.examhelper.store.Db;
import com.examhelper.web.ApiException;
import com.examhelper.web.dto.IndexStartResponse;
import com.examhelper.web.dto.IndexStatusResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 续跑对账：同 job 新 run、跳过已完成片段、用量跨 run 累计、快照虚高/落后修正、并发继续 409。 */
class IndexResumeTest {

    @TempDir
    Path dir;

    @Test
    void resumeKeepsJobAddsRunSkipsIndexedChunksAndKeepsUsage() {
        Db db = openDb(dir, 2);
        String courseId = "c-resume";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "第一章/a.pptx", 4);
        seedFile(db, courseId, "d2", "第一章/b.pptx", 2);
        ExamHelperProperties properties = props(dir, 2);
        IndexTestSupport.RecordingLlm llm = new IndexTestSupport.RecordingLlm(properties, db);
        ExecutorService executor = IndexTestSupport.executor();
        try {
            IndexService first = IndexTestSupport.service(db, properties, executor,
                    stopAfterFirstBatch(db, llm, properties), new IndexExecutionRegistry(),
                    new IndexSnapshotStore(db));
            IndexStartResponse run1 = first.start(courseId);
            IndexJobRow partial = awaitTerminal(db, courseId);
            assertEquals("PARTIAL", partial.status());
            assertEquals("USER_STOPPED", partial.stopReason());

            IndexRunRow oldRun = db.getIndexRun(run1.runId());
            assertEquals("PARTIAL", oldRun.status());
            assertEquals(0, oldRun.startProcessed());
            assertEquals(2, oldRun.runProcessed());
            assertEquals(15, partial.tokensUsed(), "第一批实际用量必须累计到 job");
            assertEquals(1, llm.calls());
            String firstRequest = llm.requests().get(0);
            assertTrue(firstRequest.contains("d1-c0") && firstRequest.contains("d1-c1"),
                    "第一批请求必须包含尚未索引的片段");
            long oldFinishedAt = oldRun.finishedAt();


            IndexTestSupport.RecordingLlm resumeLlm =
                    new IndexTestSupport.RecordingLlm(properties, db);
            IndexService second = IndexTestSupport.service(db, properties, executor,
                    new ChunkIndexer(db, resumeLlm, properties), new IndexExecutionRegistry(),
                    new IndexSnapshotStore(db));
            IndexStartResponse run2 = second.start(courseId);
            IndexJobRow done = awaitTerminal(db, courseId);

            assertEquals("DONE", done.status());
            assertEquals(run1.jobId(), run2.jobId(), "续跑沿用同一逻辑 job");
            assertNotEquals(run1.runId(), run2.runId(), "续跑必须创建新 run");
            IndexRunRow resumed = db.getIndexRun(run2.runId());
            assertEquals(run1.runId(), resumed.resumedFromRunId());
            assertEquals(2, resumed.startProcessed(), "对账完成量作为新 run 起点");
            assertEquals(4, resumed.runProcessed(), "runProcessed 只统计本次运行");
            assertEquals(2, resumeLlm.calls(), "只应处理两个未完成批次");
            for (String request : resumeLlm.requests()) {
                assertFalse(request.contains("d1-c0"), "已完成片段不得进入续跑输入");
                assertFalse(request.contains("d1-c1"), "已完成片段不得进入续跑输入");
            }
            assertEquals(45, done.tokensUsed(), "用量按 job 跨 run 累计，不被新 run 清零");
            assertEquals(2, done.totalFiles());
            assertEquals(2, done.processedFiles());

            IndexRunRow oldRunAfter = db.getIndexRun(run1.runId());
            assertEquals("PARTIAL", oldRunAfter.status(), "旧 run 终态不得改写");
            assertEquals("USER_STOPPED", oldRunAfter.stopReason(), "旧 PARTIAL 原因不得改写");
            assertEquals(oldFinishedAt, oldRunAfter.finishedAt());
            assertEquals(2, oldRunAfter.runProcessed());

            IndexStatusResponse state = second.state(courseId);
            assertEquals(6, state.total());
            assertEquals(6, state.processed(), "processed 含历史完成量");
            assertEquals(4, state.runProcessed(), "runProcessed 只含本次运行");
            assertEquals(2, state.skipped());
            assertEquals(resumed.startedAt(), state.startedAt(), "ETA 以本次 run 起点为准");
            assertEquals(done.finishedAt() - resumed.startedAt(), state.elapsedMs(),
                    "elapsedMs 不得从上一段 run 或 job 创建时间起算");
            assertTrue(state.startedAt() >= oldRun.startedAt());
            assertEquals(state.total() - state.processed(), 0);
            assertEquals(state.processed(), state.skipped() + state.runProcessed());
            assertTrue(state.mapComplete());
            assertTrue(state.mapVersion() > 0);
            assertNull(state.stopReason());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void resumeReconcilesVirtualHighSnapshotAndFileCounts() {
        Db db = openDb(dir, 2);
        String courseId = "c-high";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "第一章/a.pptx", 3);
        seedFile(db, courseId, "d2", "第一章/b.pptx", 1);
        db.upsertChunkIndex("d1-c0", "摘要", "[]", "了解", "RULE");
        long now = System.currentTimeMillis();
        db.createIndexJob("job-high", courseId, null, 4, 0, 99, 99, 120000, "offline", now);
        db.createIndexRun("run-high", "job-high", 1, null, 0, now);
        db.markIndexJobCurrentRun("job-high", "run-high", now);
        assertTrue(db.finishIndex("run-high", "job-high", "PARTIAL", "STOPPED", "USER_STOPPED",
                null, 4, 99, 99, 0, 4, 0, 0, 0, 0, false, now));

        ExamHelperProperties properties = props(dir, 2);
        ExecutorService executor = IndexTestSupport.executor();
        try {
            IndexService service = IndexTestSupport.service(db, properties, executor,
                    new ChunkIndexer(db, new LlmClient(properties, db), properties),
                    new IndexExecutionRegistry(), new IndexSnapshotStore(db));
            IndexStartResponse resumed = service.start(courseId);
            assertEquals(1, resumed.processedChunks(),
                    "快照虚高不得沿用，以 chunk_index 实际完成量修正");

            IndexJobRow done = awaitTerminal(db, courseId);
            assertEquals("DONE", done.status());
            IndexRunRow run = db.getIndexRun(resumed.runId());
            assertEquals(1, run.startProcessed());
            assertEquals(3, run.runProcessed());
            assertEquals(2, done.totalFiles(), "文件计数按计划集合重算");
            assertEquals(2, done.processedFiles());
            assertEquals(4, done.processedChunks());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void resumeReconcilesSnapshotLowerThanActual() {
        Db db = openDb(dir, 2);
        String courseId = "c-low";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "a.pptx", 2);
        db.upsertChunkIndex("d1-c0", "摘要", "[]", "了解", "RULE");
        db.upsertChunkIndex("d1-c1", "摘要", "[]", "了解", "RULE");
        long now = System.currentTimeMillis();
        db.createIndexJob("job-low", courseId, null, 2, 0, 2, 0, 120000, "offline", now);
        db.createIndexRun("run-low", "job-low", 1, null, 0, now);
        db.markIndexJobCurrentRun("job-low", "run-low", now);
        assertTrue(db.finishIndex("run-low", "job-low", "FAILED", "FAILED", null, "INDEX_FAILED",
                0, 2, 0, 0, 0, 0, 0, 0, 0, false, now));

        ExamHelperProperties properties = props(dir, 2);
        IndexTestSupport.RecordingLlm llm = new IndexTestSupport.RecordingLlm(properties, db);
        ExecutorService executor = IndexTestSupport.executor();
        try {
            IndexService service = IndexTestSupport.service(db, properties, executor,
                    new ChunkIndexer(db, llm, properties), new IndexExecutionRegistry(),
                    new IndexSnapshotStore(db));
            IndexStartResponse resumed = service.start(courseId);
            assertEquals(2, resumed.processedChunks(), "快照落后时修正为实际完成量");

            IndexJobRow done = awaitTerminal(db, courseId);
            assertEquals("DONE", done.status());
            IndexRunRow run = db.getIndexRun(resumed.runId());
            assertEquals(2, run.startProcessed());
            assertEquals(0, run.runProcessed(), "已完成片段不重复处理");
            assertEquals(0, llm.calls(), "已完成片段不重复调用 LLM");
            assertEquals(1, done.processedFiles());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void concurrentResumeOnlyAllowsOneRunningRun() throws Exception {
        Db db = openDb(dir, 2);
        String courseId = "c-concurrent-resume";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "a.pptx", 1);
        long now = System.currentTimeMillis();
        db.createIndexJob("job-int", courseId, null, 1, 0, 1, 0, 120000, "offline", now);
        db.createIndexRun("run-int", "job-int", 1, null, 0, now);
        db.markIndexJobCurrentRun("job-int", "run-int", now);
        db.markIndexInterrupted("job-int", "run-int", now);

        ExamHelperProperties properties = props(dir, 2);
        ExecutorService executor = IndexTestSupport.executor();
        ExecutorService callers = Executors.newFixedThreadPool(2);
        IndexExecutionRegistry registry = new IndexExecutionRegistry();
        IndexTestSupport.BlockingIndexer indexer = new IndexTestSupport.BlockingIndexer(
                db, new LlmClient(properties, db), properties, 1);
        IndexService service = IndexTestSupport.service(db, properties, executor, indexer,
                registry, new IndexSnapshotStore(db));
        CountDownLatch gate = new CountDownLatch(1);
        try {
            List<Future<Object>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(callers.submit(() -> {
                    gate.await(5, TimeUnit.SECONDS);
                    try {
                        return service.start(courseId);
                    } catch (ApiException e) {
                        return e;
                    }
                }));
            }
            gate.countDown();
            List<Object> results = new ArrayList<>();
            for (Future<Object> future : futures) {
                results.add(future.get(5, TimeUnit.SECONDS));
            }
            long accepted = results.stream().filter(IndexStartResponse.class::isInstance).count();
            assertEquals(1, accepted, "同一课程并发继续只能有一个执行体");
            ApiException rejected = (ApiException) results.stream()
                    .filter(ApiException.class::isInstance).findFirst().orElseThrow();
            assertEquals(409, rejected.status());
            assertEquals("INDEX_RUNNING", rejected.code());
            IndexStartResponse started = (IndexStartResponse) results.stream()
                    .filter(IndexStartResponse.class::isInstance).findFirst().orElseThrow();
            assertEquals("job-int", started.jobId(), "继续索引沿用原 job");
            assertEquals(2, db.nextIndexRunSeq("job-int") - 1,
                    "只允许新增一条 run（原 run#1 + 继续 run#2）");
        } finally {
            indexer.release.countDown();
            callers.shutdownNow();
            executor.shutdownNow();
        }
    }

    private static ChunkIndexer stopAfterFirstBatch(Db db, IndexTestSupport.RecordingLlm llm,
                                                    ExamHelperProperties properties) {
        return new ChunkIndexer(db, llm, properties) {
            @Override
            public Result index(String courseId, String ownerId, String indexRunId,
                                ProgressListener listener) {
                ProgressListener wrapper = new ProgressListener() {
                    @Override
                    public void onPlanned(int total, int skipped, int batchCount) {
                        listener.onPlanned(total, skipped, batchCount);
                    }

                    @Override
                    public void onBatchStart(int batchIndex, List<String> files, int overflow) {
                        listener.onBatchStart(batchIndex, files, overflow);
                    }

                    @Override
                    public void onBatchEnd(Delta delta) {
                        listener.onBatchEnd(delta);
                        db.requestIndexStop(indexRunId, "USER_STOPPED",
                                System.currentTimeMillis());
                    }

                    @Override
                    public boolean shouldStop() {
                        return listener.shouldStop();
                    }
                };
                return super.index(courseId, ownerId, indexRunId, wrapper);
            }
        };
    }
}