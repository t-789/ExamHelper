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

import com.examhelper.billing.QuotaService;
import com.examhelper.config.ExamHelperProperties;
import com.examhelper.config.IndexBudgetProperties;
import com.examhelper.llm.LlmClient;
import com.examhelper.model.Models.IndexJobRow;
import com.examhelper.model.Models.IndexRunRow;
import com.examhelper.model.Models.KnowledgeMapRow;
import com.examhelper.store.Db;
import com.examhelper.web.dto.IndexStatusResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 阶段顺序、无提前 DONE、终态条件更新单胜者、持久化停止候选。 */
class IndexStateMachineTest {

    @TempDir
    Path dir;

    @Test
    void phaseOrderReachesDoneWithoutStopReason() {
        Db db = openDb(dir, 1);
        String courseId = "c-phases";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "a.pptx", 2);
        ExamHelperProperties properties = props(dir, 1);
        List<String> observed = new ArrayList<>();
        KnowledgeMapBuilder mapBuilder = new KnowledgeMapBuilder(db) {
            @Override
            public KnowledgeMapRow build(String id) {
                observed.add(db.currentIndexJob(id).phase());
                return super.build(id);
            }
        };
        ExamBlueprintBuilder blueprintBuilder = new ExamBlueprintBuilder(db) {
            @Override
            public String build(String id) {
                observed.add(db.currentIndexJob(id).phase());
                return super.build(id);
            }
        };
        ExecutorService executor = IndexTestSupport.executor();
        try {
            IndexService indexService = serviceWithBuilders(db, properties, executor,
                    new ChunkIndexer(db, new LlmClient(properties, db), properties),
                    mapBuilder, blueprintBuilder, new IndexExecutionRegistry(),
                    new IndexSnapshotStore(db));
            indexService.start(courseId);
            IndexJobRow job = awaitTerminal(db, courseId);

            assertEquals(List.of("KNOWLEDGE_MAP", "EXAM_BLUEPRINT"), observed,
                    "RUNNING 内阶段必须按 CHUNK_INDEX → KNOWLEDGE_MAP → EXAM_BLUEPRINT 前进");
            assertEquals("DONE", job.status());
            assertEquals("DONE", job.phase());
            assertNull(job.stopReason(), "DONE 不得携带 stopReason");
            assertTrue(job.mapComplete());
            assertEquals(2, job.processedChunks());
            IndexRunRow run = db.getIndexRun(job.currentRunId());
            assertEquals("DONE", run.status());
            assertNull(run.stopReason());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void incompleteChunksCannotBecomeDone() {
        Db db = openDb(dir, 1);
        String courseId = "c-incomplete";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "a.pptx", 2);
        ExamHelperProperties properties = props(dir, 1);
        ChunkIndexer indexer = new ChunkIndexer(db, new LlmClient(properties, db), properties) {
            @Override
            public Result index(String id, String ownerId, String indexRunId,
                                ProgressListener listener) {
                listener.onPlanned(2, 0, 1);
                return new Result("offline", 2, 0, 0, 0, 0, 0, true);
            }
        };
        ExecutorService executor = IndexTestSupport.executor();
        try {
            IndexService indexService = IndexTestSupport.service(db, properties, executor,
                    indexer, new IndexExecutionRegistry(), new IndexSnapshotStore(db));
            indexService.start(courseId);
            IndexJobRow job = awaitTerminal(db, courseId);
            assertEquals("FAILED", job.status(), "片段未全部完成时不得 DONE");
            assertEquals("INDEX_INCOMPLETE", job.lastError());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void terminalConditionUpdateHasSingleWinner() {
        Db db = openDb(dir, 1);
        String courseId = "c-terminal";
        seedCourse(db, courseId);
        long now = System.currentTimeMillis();
        db.createIndexJob("job-1", courseId, null, 1, 0, 1, 0, 120000, "offline", now);
        db.createIndexRun("run-1", "job-1", 1, null, 0, now);
        db.markIndexJobCurrentRun("job-1", "run-1", now);

        assertTrue(db.finishIndex("run-1", "job-1", "DONE", "DONE", null, null,
                1, 1, 1, 0, 1, 0, 0, 0, 1, true, now));
        assertFalse(db.finishIndex("run-1", "job-1", "PARTIAL", "STOPPED", "USER_STOPPED",
                null, 1, 1, 1, 0, 1, 0, 0, 0, 0, false, now),
                "第二次终态写入必须失败");
        IndexJobRow job = db.getIndexJob("job-1");
        assertEquals("DONE", job.status());
        assertNull(job.stopReason(), "竞态失败方不得覆盖 stopReason");
        assertEquals(1, db.nextIndexRunSeq("job-1") - 1);
    }

    @Test
    void cancelPersistsCandidateAndEndsAsSingleUserStoppedReason() throws Exception {
        Db db = openDb(dir, 1);
        String courseId = "c-cancel";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "a.pptx", 2);
        ExamHelperProperties properties = props(dir, 1);
        IndexTestSupport.BlockingIndexer indexer = new IndexTestSupport.BlockingIndexer(
                db, new LlmClient(properties, db), properties, 2);
        ExecutorService executor = IndexTestSupport.executor();
        try {
            IndexService indexService = IndexTestSupport.service(db, properties, executor,
                    indexer, new IndexExecutionRegistry(), new IndexSnapshotStore(db));
            indexService.start(courseId);
            assertTrue(indexer.entered.await(5, TimeUnit.SECONDS));

            IndexStatusResponse stopping = indexService.stop(courseId);
            assertTrue(stopping.stopRequested(), "停止候选必须从持久化事实投影");
            IndexJobRow running = db.currentIndexJob(courseId);
            IndexRunRow run = db.getIndexRun(running.currentRunId());
            assertEquals("USER_STOPPED", run.pendingStopReason());
            assertTrue(run.stopRequested());
            assertNull(run.stopReason(), "候选尚不是最终 stopReason");

            indexer.release.countDown();
            IndexJobRow job = awaitTerminal(db, courseId);
            assertEquals("PARTIAL", job.status());
            assertEquals("USER_STOPPED", job.stopReason());
            IndexRunRow finished = db.getIndexRun(job.currentRunId());
            assertEquals("PARTIAL", finished.status());
            assertEquals("USER_STOPPED", finished.stopReason(), "最终原因唯一");
        } finally {
            indexer.release.countDown();
            executor.shutdownNow();
        }
    }

    private static IndexService serviceWithBuilders(Db db, ExamHelperProperties properties,
                                                    ExecutorService executor,
                                                    ChunkIndexer indexer,
                                                    KnowledgeMapBuilder mapBuilder,
                                                    ExamBlueprintBuilder blueprintBuilder,
                                                    IndexExecutionRegistry registry,
                                                    IndexSnapshotStore snapshots) {
        return new IndexService(indexer, mapBuilder, blueprintBuilder,
                new IndexProductValidator(db), db,
                new QuotaService(db, properties), new IndexBudgetProperties(120000),
                new com.examhelper.billing.StopReasonArbiter(db),
                registry, snapshots, executor);
    }
}