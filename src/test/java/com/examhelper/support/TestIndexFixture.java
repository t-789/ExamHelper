package com.examhelper.support;

import com.examhelper.store.Db;

/** 测试前置：把课程的索引标记为 DONE，满足生成门禁。 */
public final class TestIndexFixture {

    private TestIndexFixture() {
    }

    public static void markDone(Db db, String courseId) {
        int chunks = Math.max(1, db.listChunks(courseId).size());
        long now = System.currentTimeMillis();
        String jobId = "test-job-" + courseId;
        String runId = "test-run-" + courseId;
        db.createIndexJob(jobId, courseId, null, chunks, chunks, 1, 1, 0, "offline", now);
        db.createIndexRun(runId, jobId, 1, null, 0, now);
        db.markIndexJobCurrentRun(jobId, runId, now);
        boolean finished = db.finishIndex(runId, jobId, "DONE", "DONE", null, null,
                chunks, 1, 1, 0, chunks, 0, 0, 0, 1, true, now);
        if (!finished || db.currentIndexJob(courseId) == null
                || !"DONE".equals(db.currentIndexJob(courseId).status())) {
            throw new IllegalStateException("测试索引未能标记为 DONE: " + courseId);
        }
    }
}