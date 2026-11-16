package com.examhelper.index;

import static com.examhelper.index.IndexTestSupport.openDb;
import static com.examhelper.index.IndexTestSupport.props;
import static com.examhelper.index.IndexTestSupport.queryString;
import static com.examhelper.index.IndexTestSupport.seedCourse;
import static com.examhelper.index.IndexTestSupport.seedFile;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.config.ExamHelperProperties;
import com.examhelper.index.IndexSnapshotStore.BatchDone;
import com.examhelper.index.IndexSnapshotStore.BatchStart;
import com.examhelper.model.Models.IndexJobRow;
import com.examhelper.model.Models.IndexRunRow;
import com.examhelper.store.Db;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 启动恢复：RUNNING 无执行体转 INTERRUPTED，终态不动，候选不伪造生效，幂等与失败传播。 */
class IndexRecoveryTest {

    @TempDir
    Path dir;

    @Test
    void runningWithoutExecutorBecomesInterruptedAndKeepsSnapshot() throws Exception {
        Db db = openDb(dir, 2);
        ExamHelperProperties properties = props(dir, 2);
        String courseId = "c-running";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "第一章/a.pptx", 1);
        seedFile(db, courseId, "d2", "第一章/b.pptx", 1);
        long now = System.currentTimeMillis();
        db.createIndexJob("job-run", courseId, null, 4, 2, 2, 1, 120000, "llm", now);
        db.createIndexRun("run-run", "job-run", 1, null, 1, now);
        db.markIndexJobCurrentRun("job-run", "run-run", now);
        IndexSnapshotStore snapshots = new IndexSnapshotStore(db);
        snapshots.saveBatchStart(new BatchStart("job-run", "run-run", "CHUNK_INDEX", 1, 3,
                "[\"第一章/a.pptx\"]", 0, 4, 2, 2, 1, 0, now));
        snapshots.saveBatchDone(new BatchDone("job-run", "run-run", 2, 2, 1, 0, 1, 0, 15, 5,
                "INDEX_LLM_FALLBACK", now));
        db.requestIndexStop("run-run", "USER_STOPPED", now);
        IndexTestSupport.executeSql(dir, "UPDATE index_job SET map_version=2 WHERE job_id='job-run'");
        IndexJobRow before = db.currentIndexJob(courseId);
        long revision = before.snapshotRevision();
        assertTrue(revision > 0);

        IndexRecoveryService recovery = new IndexRecoveryService(db,
                new IndexExecutionRegistry());
        recovery.recover();

        IndexJobRow job = db.currentIndexJob(courseId);
        assertEquals("INTERRUPTED", job.status());
        assertEquals("CHUNK_INDEX", job.phase());
        assertEquals(4, job.totalChunks());
        assertEquals(2, job.processedChunks());
        assertEquals(2, job.totalFiles());
        assertEquals(1, job.processedFiles());
        assertEquals(2, job.mapVersion());
        assertEquals("INDEX_LLM_FALLBACK", job.lastError());
        assertTrue(job.currentFilesJson().contains("第一章/a.pptx"), "当前文件快照保留");
        assertEquals(1, job.batchIndex());
        assertEquals(3, job.batchCount());
        assertEquals(revision, job.snapshotRevision(), "恢复不得改写最近快照版本");
        assertNull(job.finishedAt(), "INTERRUPTED 不是终态，finishedAt 必须为空");
        assertNull(job.stopReason(), "候选尚未形成 PARTIAL，不得伪造停止生效");

        IndexRunRow run = db.getIndexRun("run-run");
        assertEquals("INTERRUPTED", run.status());
        assertEquals(1, run.startProcessed());
        assertEquals(1, run.runProcessed());
        assertEquals("USER_STOPPED", run.pendingStopReason(), "旧候选保留但不复制为最终原因");
        assertNull(run.stopReason());
        assertNull(run.finishedAt());
        assertTrue(db.runningIndexJobs().isEmpty());
    }

    @Test
    void recoveryIsIdempotentAndLeavesTerminalStatesUntouched() {
        Db db = openDb(dir, 2);
        long now = System.currentTimeMillis();
        seedCourse(db, "c-run");
        db.createIndexJob("job-run", "c-run", null, 2, 0, 1, 0, 120000, "offline", now);
        db.createIndexRun("run-run", "job-run", 1, null, 0, now);
        db.markIndexJobCurrentRun("job-run", "run-run", now);

        seedTerminal(db, "c-done", "DONE", "job-done", "run-done");
        seedTerminal(db, "c-partial", "PARTIAL", "job-partial", "run-partial");
        seedTerminal(db, "c-failed", "FAILED", "job-failed", "run-failed");
        IndexJobRow doneBefore = db.currentIndexJob("c-done");
        IndexJobRow partialBefore = db.currentIndexJob("c-partial");
        IndexJobRow failedBefore = db.currentIndexJob("c-failed");

        IndexRecoveryService recovery = new IndexRecoveryService(db,
                new IndexExecutionRegistry());
        recovery.recover();
        IndexJobRow first = db.currentIndexJob("c-run");
        long revision = first.snapshotRevision();
        recovery.recover();
        IndexJobRow second = db.currentIndexJob("c-run");

        assertEquals("INTERRUPTED", first.status());
        assertEquals("INTERRUPTED", second.status());
        assertEquals(revision, second.snapshotRevision(), "重复恢复不得再写快照");

        assertEquals(doneBefore.status(), db.currentIndexJob("c-done").status());
        assertNull(db.currentIndexJob("c-done").stopReason());
        assertEquals(doneBefore.finishedAt(), db.currentIndexJob("c-done").finishedAt());
        assertEquals(partialBefore.status(), db.currentIndexJob("c-partial").status());
        assertEquals(partialBefore.stopReason(), db.currentIndexJob("c-partial").stopReason());
        assertEquals(partialBefore.finishedAt(), db.currentIndexJob("c-partial").finishedAt());
        assertEquals(failedBefore.lastError(), db.currentIndexJob("c-failed").lastError());
        assertEquals(failedBefore.finishedAt(), db.currentIndexJob("c-failed").finishedAt());

        assertEquals(2, db.nextIndexRunSeq("job-run"), "恢复不得创建新 run");
    }

    @Test
    void activeExecutorInThisProcessIsNotInterrupted() {
        Db db = openDb(dir, 2);
        String courseId = "c-active";
        seedCourse(db, courseId);
        long now = System.currentTimeMillis();
        db.createIndexJob("job-active", courseId, null, 1, 0, 1, 0, 120000, "offline", now);
        db.createIndexRun("run-active", "job-active", 1, null, 0, now);
        db.markIndexJobCurrentRun("job-active", "run-active", now);
        IndexExecutionRegistry registry = new IndexExecutionRegistry();
        registry.register(courseId, "run-active");
        IndexRecoveryService recovery = new IndexRecoveryService(db, registry);

        recovery.recover();
        assertEquals("RUNNING", db.currentIndexJob(courseId).status(),
                "本进程仍有执行体时不得标记中断");

        registry.release(courseId, "run-active");
        recovery.recover();
        assertEquals("INTERRUPTED", db.currentIndexJob(courseId).status());
    }

    @Test
    void legacyCourseWithoutJobIsNotGivenFakeInterruptedTask() throws Exception {
        Db db = openDb(dir, 2);
        String courseId = "c-legacy";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "a.pptx", 2);
        db.upsertChunkIndex("d1-c0", "摘要", "[]", "了解", "RULE");
        String runsBefore = queryString(dir, "SELECT COUNT(*) FROM index_run");

        new IndexRecoveryService(db, new IndexExecutionRegistry()).recover();

        assertNull(db.currentIndexJob(courseId), "历史无 job 课程不得创建中断任务");
        assertEquals("0", queryString(dir,
                "SELECT COUNT(*) FROM index_job WHERE course_id='" + courseId + "'"));
        assertEquals(runsBefore, queryString(dir, "SELECT COUNT(*) FROM index_run"),
                "恢复不得为历史课程插入 run");
    }

    @Test
    void recoveryFailureAbortsStartupAndIsNotSwallowed() {
        Db db = openDb(dir, 2);
        seedCourse(db, "c-fail");
        long now = System.currentTimeMillis();
        db.createIndexJob("job-fail", "c-fail", null, 1, 0, 1, 0, 120000, "offline", now);
        db.createIndexRun("run-fail", "job-fail", 1, null, 0, now);
        db.markIndexJobCurrentRun("job-fail", "run-fail", now);

        Db failing = new Db(props(dir, 2)) {
            @Override
            public synchronized boolean markIndexInterrupted(String jobId, String runId, long at) {
                throw new IllegalStateException("disk unavailable");
            }
        };
        failing.init();
        IndexRecoveryService recovery = new IndexRecoveryService(failing,
                new IndexExecutionRegistry());

        IllegalStateException error = assertThrows(IllegalStateException.class, recovery::recover);
        assertTrue(error.getMessage().contains("INDEX_RECOVERY_FAILED"));
        assertEquals("RUNNING", db.currentIndexJob("c-fail").status(),
                "恢复失败不得留下半恢复状态");
    }

    @Test
    void retryAndUploadRecoveryHooksAreReservedAndInvoked() {
        Db db = openDb(dir, 2);
        boolean[] docHook = {false};
        boolean[] uploadHook = {false};
        IndexRecoveryService recovery = new IndexRecoveryService(db,
                new IndexExecutionRegistry()) {
            @Override
            protected void recoverRetryingDocuments() {
                docHook[0] = true;
            }

            @Override
            protected void recoverMergingUploads() {
                uploadHook[0] = true;
            }
        };

        recovery.recover();

        assertTrue(docHook[0], "RETRYING 文档恢复挂点必须被调用");
        assertTrue(uploadHook[0], "MERGING 上传恢复挂点必须被调用");
    }

    private static void seedTerminal(Db db, String courseId, String status, String jobId,
                                     String runId) {
        long now = System.currentTimeMillis();
        seedCourse(db, courseId);
        db.createIndexJob(jobId, courseId, null, 1, 0, 1, 0, 120000, "offline", now);
        db.createIndexRun(runId, jobId, 1, null, 0, now);
        db.markIndexJobCurrentRun(jobId, runId, now);
        if ("DONE".equals(status)) {
            assertTrue(db.finishIndex(runId, jobId, "DONE", "DONE", null, null,
                    1, 1, 1, 0, 1, 0, 0, 0, 1, true, now));
        } else if ("PARTIAL".equals(status)) {
            assertTrue(db.finishIndex(runId, jobId, "PARTIAL", "STOPPED", "USER_STOPPED", null,
                    1, 1, 1, 0, 1, 0, 0, 0, 0, false, now));
        } else {
            assertTrue(db.finishIndex(runId, jobId, "FAILED", "FAILED", null, "INDEX_FAILED",
                    0, 1, 0, 0, 0, 1, 0, 0, 0, false, now));
        }
        assertNotNull(db.currentIndexJob(courseId));
    }
}