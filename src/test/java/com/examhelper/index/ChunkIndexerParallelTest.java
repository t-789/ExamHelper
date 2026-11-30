package com.examhelper.index;

import static com.examhelper.index.IndexTestSupport.seedCourse;
import static com.examhelper.index.IndexTestSupport.seedFile;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.config.ExamHelperProperties;
import com.examhelper.llm.LlmClient;
import com.examhelper.store.Db;
import com.examhelper.support.StubLlmServer;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 单课程分批并行索引：真实多批并发、全量入库以及停止信号拦截后续批次。 */
class ChunkIndexerParallelTest {

    @TempDir
    Path dir;

    @Test
    void processesMultipleBatchesInParallelAndCommitsAllChunks() throws Exception {
        try (StubLlmServer stub = new StubLlmServer()) {
            stub.requestAware().usage(120, 0, 40).delayMs(200);
            ExamHelperProperties props = props(stub.baseUrl(), 1, 3);
            Db db = new Db(props);
            db.init();
            seedCourse(db, "c-par");
            seedFile(db, "c-par", "d1", "第一章/a.pptx", 5);

            ChunkIndexer indexer = new ChunkIndexer(db, new LlmClient(props, db), props);
            ChunkIndexer.Result result = indexer.index("c-par", null, "run-par",
                    new ChunkIndexer.ProgressListener() {
                    });

            assertEquals("llm", result.mode());
            assertEquals(5, result.total());
            assertEquals(5, result.indexed());
            assertEquals(0, result.failed());
            assertFalse(result.stopped());
            assertEquals(5, stub.calls(StubLlmServer.AgentKind.INDEXER));
            assertTrue(stub.maxConcurrent() >= 2,
                    "batchConcurrency=3 应触发真实并发调用，实际峰值=" + stub.maxConcurrent());
            assertEquals(5, db.indexedChunkIds("c-par").size());
        }
    }

    @Test
    void stopsSubmittingNewBatchesAfterStopSignal() throws Exception {
        try (StubLlmServer stub = new StubLlmServer()) {
            stub.requestAware().usage(120, 0, 40).delayMs(150);
            ExamHelperProperties props = props(stub.baseUrl(), 1, 2);
            Db db = new Db(props);
            db.init();
            seedCourse(db, "c-stop");
            seedFile(db, "c-stop", "d1", "第一章/a.pptx", 6);

            AtomicBoolean stop = new AtomicBoolean(false);
            AtomicInteger finishedBatches = new AtomicInteger(0);
            ChunkIndexer indexer = new ChunkIndexer(db, new LlmClient(props, db), props);
            ChunkIndexer.Result result = indexer.index("c-stop", null, "run-stop",
                    new ChunkIndexer.ProgressListener() {
                        @Override
                        public void onBatchEnd(ChunkIndexer.Delta delta) {
                            if (finishedBatches.incrementAndGet() >= 1) {
                                stop.set(true);
                            }
                        }

                        @Override
                        public boolean shouldStop() {
                            return stop.get();
                        }
                    });

            assertTrue(result.stopped(), "收到停止信号后应停止提交后续批次");
            assertTrue(result.indexed() < 6, "不应跑完全部 6 批：" + result.indexed());
            assertEquals(result.indexed(), db.indexedChunkIds("c-stop").size());
        }
    }

    private ExamHelperProperties props(String baseUrl, int batchSize, int batchConcurrency) {
        return new ExamHelperProperties(dir.toString(), "",
                new ExamHelperProperties.Llm(baseUrl, "k", "flash", "pro", 30, "false", 1),
                new ExamHelperProperties.Index(batchSize, 3, "auto", 1024, batchConcurrency),
                new ExamHelperProperties.Plan(10000, "standard", 30),
                new ExamHelperProperties.Retrieve(24),
                new ExamHelperProperties.Write(3000, 12000),
                new ExamHelperProperties.Review(false, 1, 400, ""),
                new ExamHelperProperties.Quota(false, 0, 200000, 200, 2000000),
                new ExamHelperProperties.Baseline(0.7, 0.7),
                new ExamHelperProperties.Auth(false, 168, 5, 15, "admin", "", 100000, false, false),
                new ExamHelperProperties.Invite(8, 50000L, 50, false));
    }
}
