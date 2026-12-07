package com.examhelper.billing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.config.ExamHelperProperties;
import com.examhelper.model.DomainEnums.ControlResult;
import com.examhelper.model.DomainEnums.StopReason;
import com.examhelper.model.Models.IndexJobRow;
import com.examhelper.model.Models.IndexRunRow;
import com.examhelper.model.Models.TaskRow;
import com.examhelper.store.Db;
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

/** 停止候选唯一仲裁：并发只留首个、重复幂等、终态条件更新不覆盖。 */
class StopReasonArbiterTest {

    @TempDir
    Path dir;

    @Test
    void concurrentIndexCandidatesKeepOnlyTheFirstReason() throws Exception {
        Db db = openDb();
        seedRunningRun(db);
        StopReasonArbiter arbiter = new StopReasonArbiter(db);
        ExecutorService callers = Executors.newFixedThreadPool(8);
        CountDownLatch gate = new CountDownLatch(1);
        try {
            List<Future<ControlResult>> futures = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                futures.add(callers.submit(() -> {
                    gate.await(5, TimeUnit.SECONDS);
                    return arbiter.requestIndexStop("run-1", StopReason.USER_STOPPED);
                }));
            }
            gate.countDown();
            int accepted = 0;
            int already = 0;
            for (Future<ControlResult> future : futures) {
                ControlResult result = future.get(5, TimeUnit.SECONDS);
                if (result == ControlResult.ACCEPTED) {
                    accepted++;
                } else if (result == ControlResult.ALREADY_REQUESTED) {
                    already++;
                }
            }
            assertEquals(1, accepted, "并发请求只能有一个写入首个候选");
            assertEquals(7, already, "其余请求必须返回已受理");

            IndexRunRow run = db.getIndexRun("run-1");
            assertEquals("USER_STOPPED", run.pendingStopReason());
            assertTrue(run.stopRequested());
            assertNull(run.stopReason(), "候选不是最终 stop_reason");
            assertNotNull(run.pendingStopAt());
            long firstAt = run.pendingStopAt();

            assertEquals(ControlResult.ALREADY_REQUESTED,
                    arbiter.requestIndexStop("run-1", StopReason.QUOTA_EXHAUSTED),
                    "重复停止不得替换首个原因");
            IndexRunRow after = db.getIndexRun("run-1");
            assertEquals("USER_STOPPED", after.pendingStopReason(), "原因不得被后到请求改写");
            assertEquals(firstAt, after.pendingStopAt(), "候选时间不得被后到请求改写");
        } finally {
            callers.shutdownNow();
        }
    }

    @Test
    void candidateTurnsTerminalUpdateIntoPartialWithUniqueReason() {
        Db db = openDb();
        seedRunningRun(db);
        StopReasonArbiter arbiter = new StopReasonArbiter(db);
        long now = System.currentTimeMillis();

        assertEquals(ControlResult.ACCEPTED,
                arbiter.requestIndexStop("run-1", StopReason.QUOTA_EXHAUSTED));
        assertEquals(ControlResult.ALREADY_REQUESTED,
                arbiter.requestIndexStop("run-1", StopReason.BUDGET_EXHAUSTED));
        IndexRunRow pending = db.getIndexRun("run-1");
        assertFalse(pending.stopRequested(), "额度候选不是用户停止");

        assertTrue(db.finishIndex("run-1", "job-1", "DONE", "DONE", null, null,
                1, 1, 1, 0, 1, 0, 10, 5, 1, true, now));

        IndexJobRow job = db.getIndexJob("job-1");
        assertEquals("PARTIAL", job.status(), "候选先存在时必须形成 PARTIAL");
        assertEquals("QUOTA_EXHAUSTED", job.stopReason(), "唯一原因来自首个候选");
        assertEquals("STOPPED", job.phase());
        assertFalse(job.mapComplete(), "PARTIAL 不得保留 mapComplete=true");
        IndexRunRow run = db.getIndexRun("run-1");
        assertEquals("PARTIAL", run.status());
        assertEquals("QUOTA_EXHAUSTED", run.stopReason());
        assertFalse(run.stopRequested(), "额度停止不得伪装为用户停止");
    }

    @Test
    void doneIsNotOverwrittenByLateStop() {
        Db db = openDb();
        seedRunningRun(db);
        long now = System.currentTimeMillis();
        assertTrue(db.finishIndex("run-1", "job-1", "DONE", "DONE", null, null,
                1, 1, 1, 0, 1, 0, 10, 5, 1, true, now));

        StopReasonArbiter arbiter = new StopReasonArbiter(db);
        assertEquals(ControlResult.ALREADY_DONE,
                arbiter.requestIndexStop("run-1", StopReason.USER_STOPPED));

        IndexJobRow job = db.getIndexJob("job-1");
        assertEquals("DONE", job.status());
        assertNull(job.stopReason(), "DONE 不得携带 stopReason");
        IndexRunRow run = db.getIndexRun("run-1");
        assertEquals("DONE", run.status());
        assertNull(run.stopReason());
        assertNull(run.pendingStopReason(), "DONE 后不得补写停止候选");
    }

    @Test
    void failedKeepsOriginalErrorAndRejectsStop() {
        Db db = openDb();
        seedRunningRun(db);
        long now = System.currentTimeMillis();
        assertTrue(db.finishIndex("run-1", "job-1", "FAILED", "FAILED", null,
                "INDEX_MAP_FAILED", 1, 1, 1, 0, 1, 0, 10, 5, 0, false, now));

        StopReasonArbiter arbiter = new StopReasonArbiter(db);
        assertEquals(ControlResult.NOT_RUNNING,
                arbiter.requestIndexStop("run-1", StopReason.USER_STOPPED));

        IndexJobRow job = db.getIndexJob("job-1");
        assertEquals("FAILED", job.status());
        assertEquals("INDEX_MAP_FAILED", job.lastError(), "FAILED 必须保留真实错误");
        assertNull(job.stopReason(), "FAILED 不得携带 stopReason");
        IndexRunRow run = db.getIndexRun("run-1");
        assertEquals("FAILED", run.status());
        assertEquals("INDEX_MAP_FAILED", run.lastError());
        assertNull(run.pendingStopReason());
    }

    @Test
    void taskCandidatesAreIdempotentAndOnlyUserStopMarksCancelRequested() {
        Db db = openDb();
        seedTask(db, "task-user", "RUNNING");
        seedTask(db, "task-quota", "RUNNING");
        StopReasonArbiter arbiter = new StopReasonArbiter(db);
        long now = System.currentTimeMillis();

        assertEquals(ControlResult.ACCEPTED,
                arbiter.requestTaskStop("task-user", StopReason.USER_STOPPED));
        Db.TaskControlState first = db.taskControlState("task-user");
        assertTrue(first.cancelRequested());
        assertNotNull(first.cancelRequestedAt());
        assertNotNull(first.pendingStopAt());
        long candidateAt = first.pendingStopAt();

        assertEquals(ControlResult.ALREADY_REQUESTED,
                arbiter.requestTaskStop("task-user", StopReason.BUDGET_EXHAUSTED));
        Db.TaskControlState repeated = db.taskControlState("task-user");
        assertEquals("USER_STOPPED", repeated.pendingStopReason());
        assertEquals(candidateAt, repeated.pendingStopAt(), "重复请求不得改原候选时间");

        assertTrue(db.finishTask("task-user", "DONE", null, null, 42, now));
        TaskRow task = db.getTask("task-user");
        assertEquals("PARTIAL", task.status());
        assertEquals("USER_STOPPED", task.stopReason(), "唯一原因来自用户候选");
        assertEquals(42, task.tokensUsed());
        assertNull(task.error());

        assertEquals(ControlResult.ACCEPTED,
                arbiter.requestTaskStop("task-quota", StopReason.QUOTA_EXHAUSTED));
        assertTrue(db.finishTask("task-quota", "DONE", null, null, 7, now));
        TaskRow quota = db.getTask("task-quota");
        assertEquals("PARTIAL", quota.status());
        assertEquals("QUOTA_EXHAUSTED", quota.stopReason());

        Db.TaskControlState quotaControl = db.taskControlState("task-quota");
        assertFalse(quotaControl.cancelRequested(),
                "额度停止不得把任务标记为用户已请求取消");
        assertNull(quotaControl.cancelRequestedAt());
    }

    @Test
    void naturalDoneAndRealFailureDoNotCarryStopReason() {
        Db db = openDb();
        seedTask(db, "task-done", "RUNNING");
        seedTask(db, "task-failed", "RUNNING");
        long now = System.currentTimeMillis();

        assertTrue(db.finishTask("task-done", "DONE", null, null, 11, now));
        TaskRow done = db.getTask("task-done");
        assertEquals("DONE", done.status());
        assertNull(done.stopReason(), "DONE 不得携带 stopReason");

        assertTrue(db.finishTask("task-failed", "FAILED", "LLM_DOWN", null, 3, now));
        TaskRow failed = db.getTask("task-failed");
        assertEquals("FAILED", failed.status());
        assertEquals("LLM_DOWN", failed.error());
        assertNull(failed.stopReason(), "FAILED 不得携带 stopReason");

        StopReasonArbiter arbiter = new StopReasonArbiter(db);
        assertEquals(ControlResult.NOT_RUNNING,
                arbiter.requestTaskStop("task-failed", StopReason.USER_STOPPED));
        assertNull(db.taskControlState("task-failed").pendingStopReason());
    }

    @Test
    void pendingTaskStopsImmediatelyWithoutWaitingForWorker() {
        Db db = openDb();
        seedTask(db, "task-pending", "PENDING");
        StopReasonArbiter arbiter = new StopReasonArbiter(db);

        assertEquals(ControlResult.ACCEPTED,
                arbiter.requestTaskStop("task-pending", StopReason.USER_STOPPED));
        TaskRow stopped = db.getTask("task-pending");
        assertEquals("PARTIAL", stopped.status());
        assertEquals("USER_STOPPED", stopped.stopReason());
        assertNull(stopped.error());
        assertTrue(stopped.finishedAt() > 0);
        assertTrue(db.taskControlState("task-pending").cancelRequested());
        assertTrue(db.listTaskEvents("task-pending").stream()
                .anyMatch(e -> "CANCEL".equals(e.phase()) && "USER_STOPPED".equals(e.message())));
        assertFalse(db.startPendingTask("task-pending"), "已取消的排队任务不得再切回 RUNNING");
        assertEquals(ControlResult.ALREADY_PARTIAL,
                arbiter.requestTaskStop("task-pending", StopReason.USER_STOPPED));
    }

    private Db openDb() {
        ExamHelperProperties props = new ExamHelperProperties(dir.toString(), "", null, null,
                null, null, null, null, null, null, null, null);
        Db db = new Db(props);
        db.init();
        return db;
    }

    private static void seedRunningRun(Db db) {
        long now = System.currentTimeMillis();
        db.insertCourse(new com.examhelper.model.Models.Course("c1", "课程", "HARD", now), null);
        db.createIndexJob("job-1", "c1", null, 1, 0, 1, 0, 120000, "offline", now);
        db.createIndexRun("run-1", "job-1", 1, null, 0, now);
        db.markIndexJobCurrentRun("job-1", "run-1", now);
    }

    private static void seedTask(Db db, String taskId, String status) {
        long now = System.currentTimeMillis();
        db.insertCourse(new com.examhelper.model.Models.Course("c-" + taskId, "课程", "HARD", now),
                null);
        db.insertTask(new TaskRow(taskId, "c-" + taskId, "整理必考点", status, null, 0, null,
                now, 0, null, "standard", false, null, 0, null));
    }
}