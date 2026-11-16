package com.examhelper.index;

import static com.examhelper.index.IndexTestSupport.awaitTerminal;
import static com.examhelper.index.IndexTestSupport.openDb;
import static com.examhelper.index.IndexTestSupport.props;
import static com.examhelper.index.IndexTestSupport.seedCourse;
import static com.examhelper.index.IndexTestSupport.seedFile;
import static com.examhelper.index.IndexTestSupport.service;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.config.ExamHelperProperties;
import com.examhelper.llm.LlmClient;
import com.examhelper.model.DomainEnums.IndexStatus;
import com.examhelper.model.Models.IndexJobRow;
import com.examhelper.store.Db;
import com.examhelper.web.ApiException;
import com.examhelper.web.dto.IndexStartResponse;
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

/** 索引准入：唯一执行体、409 语义、DONE 后新 job、提交失败收尾。 */
class IndexAdmissionTest {

    @TempDir
    Path dir;

    @Test
    void concurrentStartOnlyAllowsOneRunningRun() throws Exception {
        Db db = openDb(dir, 10);
        String courseId = "c-admission";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "第一章/a.pptx", 1);
        ExamHelperProperties properties = props(dir, 10);
        ExecutorService executor = IndexTestSupport.executor();
        ExecutorService callers = Executors.newFixedThreadPool(2);
        IndexExecutionRegistry registry = new IndexExecutionRegistry();
        IndexTestSupport.BlockingIndexer indexer = new IndexTestSupport.BlockingIndexer(
                db, new LlmClient(properties, db), properties, 1);
        IndexService indexService = service(db, properties, executor, indexer, registry,
                new IndexSnapshotStore(db));
        CountDownLatch gate = new CountDownLatch(1);
        try {
            List<Future<Object>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(callers.submit(() -> {
                    gate.await(5, TimeUnit.SECONDS);
                    try {
                        return indexService.start(courseId);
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
            long rejected = results.stream().filter(ApiException.class::isInstance).count();
            assertEquals(1, accepted, "只能有一个标签页获得准入");
            assertEquals(1, rejected, "另一个请求必须被拒绝");
            ApiException conflict = (ApiException) results.stream()
                    .filter(ApiException.class::isInstance).findFirst().orElseThrow();
            assertEquals(409, conflict.status());
            assertEquals("INDEX_RUNNING", conflict.code());
            IndexStartResponse started = (IndexStartResponse) results.stream()
                    .filter(IndexStartResponse.class::isInstance).findFirst().orElseThrow();
            assertEquals(IndexStatus.RUNNING, started.status());
            assertFalse(started.jobId().isBlank());
            assertFalse(started.runId().isBlank());
            assertEquals(1, started.totalChunks());
            assertEquals(0, started.processedChunks());
            assertNotNull(started.mode());

            indexer.release.countDown();
            IndexJobRow job = awaitTerminal(db, courseId);
            assertEquals("FAILED", job.status(), "未写成果的阻塞索引应按未完成收尾");
            assertEquals(2, db.nextIndexRunSeq(job.jobId()), "同一 job 只应有一条 run");
            assertNull(db.runningIndexRun(job.jobId()));
            assertFalse(registry.isRunning(courseId), "终态后执行体登记必须释放");
        } finally {
            indexer.release.countDown();
            callers.shutdownNow();
            executor.shutdownNow();
        }
    }

    @Test
    void startReturnsIndexStoppingWhenCandidateNotFinished() throws Exception {
        Db db = openDb(dir, 10);
        String courseId = "c-stopping";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "a.pptx", 1);
        long now = System.currentTimeMillis();
        db.createIndexJob("job-1", courseId, null, 1, 0, 1, 0, 120000, "offline", now);
        db.createIndexRun("run-1", "job-1", 1, null, 0, now);
        db.markIndexJobCurrentRun("job-1", "run-1", now);
        db.requestIndexStop("run-1", "USER_STOPPED", now);
        IndexTestSupport.executeSql(dir, "UPDATE index_job SET status='INTERRUPTED' "
                + "WHERE job_id='job-1'");

        ExamHelperProperties properties = props(dir, 10);
        ExecutorService executor = IndexTestSupport.executor();
        IndexExecutionRegistry registry = new IndexExecutionRegistry();
        try {
            IndexService indexService = service(db, properties, executor,
                    new ChunkIndexer(db, new LlmClient(properties, db), properties), registry,
                    new IndexSnapshotStore(db));
            ApiException conflict = assertThrows(ApiException.class,
                    () -> indexService.start(courseId));
            assertEquals(409, conflict.status());
            assertEquals("INDEX_STOPPING", conflict.code());
            assertFalse(registry.isRunning(courseId));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void doneThenStartCreatesNewJobAndKeepsOldRunReadOnly() throws Exception {
        Db db = openDb(dir, 10);
        String courseId = "c-new-job";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "a.pptx", 1);
        ExamHelperProperties properties = props(dir, 10);
        ExecutorService executor = IndexTestSupport.executor();
        IndexExecutionRegistry registry = new IndexExecutionRegistry();
        try {
            IndexService indexService = service(db, properties, executor,
                    new ChunkIndexer(db, new LlmClient(properties, db), properties), registry,
                    new IndexSnapshotStore(db));
            IndexStartResponse first = indexService.start(courseId);
            assertEquals("DONE", awaitTerminal(db, courseId).status());
            IndexStartResponse second = indexService.start(courseId);
            assertEquals("DONE", awaitTerminal(db, courseId).status());

            assertNotEquals(first.jobId(), second.jobId(), "DONE 后重新索引必须创建新 job");
            IndexJobRow oldJob = db.getIndexJob(first.jobId());
            assertFalse(oldJob.current(), "旧 job 必须转为非当前");
            assertEquals("DONE", db.getIndexRun(first.runId()).status(),
                    "旧 run 保持只读终态");
            IndexJobRow newJob = db.getIndexJob(second.jobId());
            assertTrue(newJob.current());
            assertEquals(1, db.nextIndexRunSeq(second.jobId()) - 1,
                    "新 job 的 run 从 1 开始");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void submitFailureReleasesRegistryAndWritesFailed() {
        Db db = openDb(dir, 10);
        String courseId = "c-submit-fail";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "a.pptx", 1);
        ExamHelperProperties properties = props(dir, 10);
        ExecutorService dead = Executors.newSingleThreadExecutor();
        dead.shutdown();
        IndexExecutionRegistry registry = new IndexExecutionRegistry();
        try {
            IndexService indexService = service(db, properties, dead,
                    new ChunkIndexer(db, new LlmClient(properties, db), properties), registry,
                    new IndexSnapshotStore(db));
            ApiException failure = assertThrows(ApiException.class,
                    () -> indexService.start(courseId));
            assertEquals(500, failure.status());
            assertEquals("INDEX_SUBMIT_FAILED", failure.code());

            IndexJobRow job = db.currentIndexJob(courseId);
            assertNotNull(job);
            assertEquals("FAILED", job.status(), "提交失败不得留下假 RUNNING");
            assertEquals("INDEX_SUBMIT_FAILED", job.lastError());
            assertEquals("FAILED", db.getIndexRun(job.currentRunId()).status());
            assertFalse(registry.isRunning(courseId));
        } finally {
        }
    }
}