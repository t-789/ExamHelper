package com.examhelper.index;

import static com.examhelper.index.IndexTestSupport.awaitTerminal;
import static com.examhelper.index.IndexTestSupport.openDb;
import static com.examhelper.index.IndexTestSupport.props;
import static com.examhelper.index.IndexTestSupport.queryString;
import static com.examhelper.index.IndexTestSupport.seedCourse;
import static com.examhelper.index.IndexTestSupport.seedFile;
import static com.examhelper.index.IndexTestSupport.service;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.billing.QuotaService;
import com.examhelper.billing.TokenMeter;
import com.examhelper.config.ExamHelperProperties;
import com.examhelper.index.IndexBatchCommitter.ChunkIndexChange;
import com.examhelper.llm.LlmClient;
import com.examhelper.model.Models.IndexJobRow;
import com.examhelper.model.Models.IndexRunRow;
import com.examhelper.model.Models.TraceRow;
import com.examhelper.store.Db;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 批成果单事务：失败批只回滚本批，已提交批可被续跑跳过，看板键不变。 */
class IndexBatchCommitTest {

    @TempDir
    Path dir;

    @Test
    void failingBatchKeepsCommittedBatchesAndResumeSkipsThem() {
        Db db = openDb(dir, 2);
        String courseId = "c-batch";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "第一章/a.pptx", 3);
        ExamHelperProperties properties = props(dir, 2);
        AtomicInteger commits = new AtomicInteger();
        IndexBatchCommitter failing = new IndexBatchCommitter(db) {
            @Override
            public void commit(List<ChunkIndexChange> changes) {
                if (commits.incrementAndGet() == 2) {
                    throw new IllegalStateException("batch crash");
                }
                super.commit(changes);
            }
        };
        ChunkIndexer crashing = new ChunkIndexer(db, new LlmClient(properties, db), properties,
                failing);
        assertThrows(IllegalStateException.class, () -> crashing.index(courseId, null, "run-crash",
                new ChunkIndexer.ProgressListener() {
                }));

        Set<String> indexed = db.indexedChunkIds(courseId);
        assertEquals(2, indexed.size(), "第一批成果必须保留，崩溃批不得半提交");

        ExecutorService executor = IndexTestSupport.executor();
        IndexExecutionRegistry registry = new IndexExecutionRegistry();
        try {
            IndexService indexService = service(db, properties, executor,
                    new ChunkIndexer(db, new LlmClient(properties, db), properties), registry,
                    new IndexSnapshotStore(db));
            indexService.start(courseId);
            IndexJobRow job = awaitTerminal(db, courseId);
            assertEquals("DONE", job.status());
            assertEquals(3, job.processedChunks(), "续跑后全部片段完成");
            IndexRunRow run = db.getIndexRun(job.currentRunId());
            assertEquals(2, run.startProcessed(), "已提交批不计入本次处理");
            assertEquals(1, run.runProcessed(), "失败批只重跑未完成片段");
            assertEquals(3, db.indexedChunkIds(courseId).size());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void batchTransactionRollsBackWholeBatch() throws Exception {
        Db db = openDb(dir, 2);
        String courseId = "c-rollback";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "a.pptx", 3);
        IndexBatchCommitter committer = new IndexBatchCommitter(db);
        committer.commit(List.of(change("d1-c0")));
        IndexTestSupport.executeSql(dir, """
                CREATE TRIGGER fail_c2 BEFORE UPDATE ON chunk WHEN NEW.id='d1-c2'
                BEGIN SELECT RAISE(ABORT,'boom'); END""");

        assertThrows(IllegalStateException.class,
                () -> committer.commit(List.of(change("d1-c1"), change("d1-c2"))));

        Set<String> indexed = db.indexedChunkIds(courseId);
        assertEquals(Set.of("d1-c0"), indexed, "本批 chunk_index 与摘要必须同事务回滚");
    }

    @Test
    void traceKeepsBoardKeyWhileLinkingRun() {
        Db db = openDb(dir, 2);
        String courseId = "c-trace";
        seedCourse(db, courseId);
        String boardKey = "course:" + courseId;
        db.insertTrace(new TraceRow(boardKey, null, "Indexer", "flash", 10, 2, 3, 5, null,
                true, null, "req-1"), "run-1");

        assertEquals(boardKey, db.listTraces(boardKey).get(0).taskId(),
                "看板仍按原 task_id 聚合");
        assertEquals(13, db.totalTokens(boardKey).total());
        TokenMeter meter = new TokenMeter(db, new QuotaService(db, props(dir, 2)));
        assertEquals(13, meter.dashboard(courseId, "CLEAN").get("indexTokens"));
        try {
            assertEquals("run-1", queryString(dir,
                    "SELECT index_run_id FROM agent_trace WHERE task_id='" + boardKey + "'"));
            assertEquals(boardKey, queryString(dir,
                    "SELECT task_id FROM agent_trace WHERE index_run_id='run-1'"));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        assertTrue(db.listTraces(boardKey).get(0).success());
    }

    private static ChunkIndexChange change(String chunkId) {
        return new ChunkIndexChange(chunkId, "摘要-" + chunkId, "[]", "了解", "RULE");
    }
}