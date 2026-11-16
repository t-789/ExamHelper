package com.examhelper.index;

import static com.examhelper.index.IndexTestSupport.awaitTerminal;
import static com.examhelper.index.IndexTestSupport.openDb;
import static com.examhelper.index.IndexTestSupport.props;
import static com.examhelper.index.IndexTestSupport.seedCourse;
import static com.examhelper.index.IndexTestSupport.seedFile;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.config.ExamHelperProperties;
import com.examhelper.llm.LlmClient;
import com.examhelper.model.DomainEnums.IndexStatus;
import com.examhelper.model.DomainEnums.SnapshotStatus;
import com.examhelper.model.Models.IndexJobRow;
import com.examhelper.model.Models.IndexRunRow;
import com.examhelper.store.Db;
import com.examhelper.web.dto.IndexStatusResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** index-status 持久化投影：IDLE 零计数、文件截断、处理完成口径与失败文件跨 run 累积。 */
class IndexStatusProjectionTest {

    @TempDir
    Path dir;

    @Test
    void idleProjectionHasZeroCountsAndNoFileProgress() {
        Db db = openDb(dir, 2);
        ExamHelperProperties properties = props(dir, 2);
        ExecutorService executor = IndexTestSupport.executor();
        try {
            IndexService indexService = IndexTestSupport.service(db, properties, executor,
                    new ChunkIndexer(db, new LlmClient(properties, db), properties),
                    new IndexExecutionRegistry(), new IndexSnapshotStore(db));
            IndexStatusResponse state = indexService.state("c-no-job");
            assertEquals(IndexStatus.IDLE, state.status());
            assertEquals("", state.jobId());
            assertEquals("", state.runId());
            assertEquals(0, state.totalFiles());
            assertEquals(0, state.processedFiles());
            assertEquals(0, state.failedFiles());
            assertEquals(0, state.currentFileOverflow());
            assertFalse(state.fileProgressAvailable(), "无 job 时不得伪造文件进度");
            assertEquals(0, state.snapshotRevision());
            assertEquals(0, state.snapshotSavedAt());
            assertEquals(SnapshotStatus.SAVED, state.snapshotStatus());
            assertNull(state.lastError());
            assertEquals(IndexStatus.IDLE, indexService.stop("c-no-job").status(),
                    "无 job 课程停止应保持 IDLE");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void batchAcrossFourFilesTruncatesCurrentFiles() {
        Db db = openDb(dir, 4);
        String courseId = "c-files";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "a.pptx", 1);
        seedFile(db, courseId, "d2", "b.pptx", 1);
        seedFile(db, courseId, "d3", "c.pptx", 1);
        seedFile(db, courseId, "d4", "d.pptx", 1);
        ExamHelperProperties properties = props(dir, 4);
        ExecutorService executor = IndexTestSupport.executor();
        try {
            IndexService indexService = IndexTestSupport.service(db, properties, executor,
                    new ChunkIndexer(db, new LlmClient(properties, db), properties),
                    new IndexExecutionRegistry(), new IndexSnapshotStore(db));
            indexService.start(courseId);
            IndexJobRow job = awaitTerminal(db, courseId);
            assertEquals("DONE", job.status());
            assertEquals(4, job.totalFiles());
            assertEquals(4, job.processedFiles());
            assertEquals(1, job.currentFileOverflow());
            IndexStatusResponse state = indexService.state(courseId);
            assertEquals(3, state.currentFiles().size(), "当前文件最多展开 3 个");
            assertEquals(1, state.currentFileOverflow(), "剩余文件数单独投影");
            assertTrue(state.fileProgressAvailable());
            assertEquals(4, state.totalFiles());
            assertEquals(4, state.processedFiles());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void processedFileRequiresAllChunksIndexed() {
        Db db = openDb(dir, 2);
        String courseId = "c-processed-files";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "a.pptx", 2);
        seedFile(db, courseId, "d2", "b.pptx", 1);
        assertEquals(2, db.countIndexTotalFiles(courseId));
        assertEquals(0, db.countIndexProcessedFiles(courseId));

        db.upsertChunkIndex("d1-c0", "摘要", "[]", "了解", "RULE");
        assertEquals(0, db.countIndexProcessedFiles(courseId), "文件部分完成不得提前计数");
        db.upsertChunkIndex("d1-c1", "摘要", "[]", "了解", "RULE");
        assertEquals(1, db.countIndexProcessedFiles(courseId), "全部片段完成才计入文件");
        db.upsertChunkIndex("d2-c0", "摘要", "[]", "了解", "RULE");
        assertEquals(2, db.countIndexProcessedFiles(courseId));

        ExamHelperProperties properties = props(dir, 2);
        ExecutorService executor = IndexTestSupport.executor();
        try {
            IndexService indexService = IndexTestSupport.service(db, properties, executor,
                    new ChunkIndexer(db, new LlmClient(properties, db), properties),
                    new IndexExecutionRegistry(), new IndexSnapshotStore(db));
            indexService.start(courseId);
            IndexJobRow job = awaitTerminal(db, courseId);
            assertEquals("DONE", job.status());
            assertEquals(2, job.processedFiles());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void totalFilesCountsOnlyDocumentsWithChunks() {
        Db db = openDb(dir, 2);
        String courseId = "c-total-files";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "a.pptx", 2);
        seedFile(db, courseId, "d2", "b.pptx", 1);
        db.insertDocument(new com.examhelper.model.Models.DocumentRow("d3", courseId,
                "c-error.pptx", "pptx", "LECTURE", 0, 0, 0, 0, "解析失败", "ERROR", 0, 0, 0),
                "sha-d3");
        assertEquals(2, db.countIndexTotalFiles(courseId),
                "无片段的 SKIPPED/ERROR/LOW_TEXT 文档不计入计划文件数");
    }

    @Test
    void fileProgressFieldsAppearOnlyAfterJobExists() {
        Db db = openDb(dir, 2);
        String courseId = "c-file-fields";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "a.pptx", 2);
        ExamHelperProperties properties = props(dir, 2);
        ExecutorService executor = IndexTestSupport.executor();
        try {
            IndexService indexService = IndexTestSupport.service(db, properties, executor,
                    new ChunkIndexer(db, new LlmClient(properties, db), properties),
                    new IndexExecutionRegistry(), new IndexSnapshotStore(db));
            IndexStatusResponse idle = indexService.state(courseId);
            assertFalse(idle.fileProgressAvailable(), "无 job 时不得伪造文件进度");

            long now = System.currentTimeMillis();
            db.createIndexJob("job-fields", courseId, null, 2, 0, 1, 0, 120000, "llm", now);
            db.createIndexRun("run-fields", "job-fields", 1, null, 0, now);
            db.markIndexJobCurrentRun("job-fields", "run-fields", now);

            IndexStatusResponse running = indexService.state(courseId);
            assertEquals(2, running.total());
            assertEquals(0, running.processed());
            assertEquals(1, running.totalFiles());
            assertEquals(0, running.processedFiles(), "未完成片段不得提前增加文件计数");
            assertEquals(0, running.currentFileOverflow());
            assertTrue(running.fileProgressAvailable(), "有 job 后文件字段必须复用 index-status");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void failedFilesAccumulatesAcrossRunsWithoutCountingUnfinished() {
        Db db = openDb(dir, 2);
        String courseId = "c-failed-files";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "a.pptx", 1);
        seedFile(db, courseId, "d2", "b.pptx", 1);
        db.upsertChunkIndex("d1-c0", "摘要", "[]", "了解", "RULE");
        long now = System.currentTimeMillis();
        db.createIndexJob("job-1", courseId, null, 2, 1, 2, 1, 120000, "llm", now);
        db.createIndexRun("run-old", "job-1", 1, null, 1, now);
        db.markIndexJobCurrentRun("job-1", "run-old", now);
        assertTrue(db.finishIndex("run-old", "job-1", "PARTIAL", "STOPPED", "USER_STOPPED",
                null, 1, 2, 1, 1, 1, 0, 0, 0, 0, false, now));

        ExamHelperProperties properties = props(dir, 2);
        IndexTestSupport.CountingLlm llm = new IndexTestSupport.CountingLlm(properties, db, true);
        ExecutorService executor = IndexTestSupport.executor();
        try {
            IndexService indexService = IndexTestSupport.service(db, properties, executor,
                    new ChunkIndexer(db, llm, properties), new IndexExecutionRegistry(),
                    new IndexSnapshotStore(db));
            indexService.start(courseId);
            IndexJobRow job = awaitTerminal(db, courseId);
            assertEquals("DONE", job.status(), "规则回退后本次计划片段已完成");
            assertEquals(2, job.failedFiles(),
                    "失败文件数 = 历史 1 + 本次失败 1，跨 run 累积");
            assertEquals(2, job.processedFiles());
            assertEquals(0, db.listChunks(courseId).size() - job.processedChunks(),
                    "失败文件不是未完成文件");
            IndexRunRow run = db.getIndexRun(job.currentRunId());
            assertEquals(1, run.startProcessed());
            assertEquals(1, run.runProcessed());
            assertEquals(1, run.failedBatches());
            assertEquals(1, llm.calls());
        } finally {
            executor.shutdownNow();
        }
    }
}