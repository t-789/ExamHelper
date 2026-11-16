package com.examhelper.index;

import static com.examhelper.index.IndexTestSupport.awaitTerminal;
import static com.examhelper.index.IndexTestSupport.openDb;
import static com.examhelper.index.IndexTestSupport.props;
import static com.examhelper.index.IndexTestSupport.seedCourse;
import static com.examhelper.index.IndexTestSupport.seedFile;
import static com.examhelper.index.IndexTestSupport.service;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.config.ExamHelperProperties;
import com.examhelper.index.IndexSnapshotStore.BatchDone;
import com.examhelper.index.IndexSnapshotStore.BatchStart;
import com.examhelper.llm.LlmClient;
import com.examhelper.model.DomainEnums.SnapshotStatus;
import com.examhelper.model.Models.IndexJobRow;
import com.examhelper.store.Db;
import com.examhelper.web.ApiException;
import com.examhelper.web.dto.IndexStatusResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 快照 revision 单调、失败不丢成果、失败后停止新 LLM、503 语义。 */
class IndexSnapshotTest {

    @TempDir
    Path dir;

    @Test
    void snapshotRevisionIsMonotonicAndMarkedSaved() {
        Db db = openDb(dir, 1);
        String courseId = "c-revision";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "a.pptx", 3);
        ExamHelperProperties properties = props(dir, 1);
        RecordingStore store = new RecordingStore(db);
        ExecutorService executor = IndexTestSupport.executor();
        try {
            IndexService indexService = service(db, properties, executor,
                    new ChunkIndexer(db, new LlmClient(properties, db), properties),
                    new IndexExecutionRegistry(), store);
            indexService.start(courseId);
            IndexJobRow job = awaitTerminal(db, courseId);
            assertEquals("DONE", job.status());
            assertTrue(store.revisions.size() >= 4, "批开始、批完成与阶段快照都应落库");
            long previous = 0;
            for (long revision : store.revisions) {
                assertTrue(revision > previous, "snapshotRevision 必须严格单调递增");
                previous = revision;
            }
            assertTrue(job.snapshotRevision() >= previous);
            assertTrue(job.snapshotSavedAt() != null && job.snapshotSavedAt() > 0);
            IndexStatusResponse state = indexService.state(courseId);
            assertEquals(SnapshotStatus.SAVED, state.snapshotStatus());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void snapshotFailureKeepsCommittedBatchAndStopsNewLlmCalls() {
        Db db = openDb(dir, 1);
        String courseId = "c-snapshot-fail";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "a.pptx", 3);
        ExamHelperProperties properties = props(dir, 1);
        IndexTestSupport.CountingLlm llm = new IndexTestSupport.CountingLlm(properties, db, false);
        IndexSnapshotStore failing = new IndexSnapshotStore(db) {
            @Override
            protected long writeBatchDone(BatchDone done) {
                if (done.processedChunks() == 2) {
                    throw new IllegalStateException("snapshot down");
                }
                return super.writeBatchDone(done);
            }
        };
        ExecutorService executor = IndexTestSupport.executor();
        try {
            IndexService indexService = service(db, properties, executor,
                    new ChunkIndexer(db, llm, properties), new IndexExecutionRegistry(), failing);
            indexService.start(courseId);
            IndexJobRow job = awaitTerminal(db, courseId);
            assertEquals("FAILED", job.status());
            assertEquals("INDEX_SNAPSHOT_WRITE_FAILED", job.lastError());
            assertEquals(2, db.indexedChunkIds(courseId).size(),
                    "失败批的成果已提交，必须保留供对账");
            assertEquals(2, llm.calls(), "快照失败后不得发起新 LLM 调用");
            assertEquals(SnapshotStatus.STALE, indexService.state(courseId).snapshotStatus(),
                    "快照失败必须投影为 STALE，而不是伪造已保存");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void batchStartSnapshotFailureStopsBeforeLlmCall() {
        Db db = openDb(dir, 1);
        String courseId = "c-start-snapshot-fail";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "a.pptx", 1);
        ExamHelperProperties properties = props(dir, 1);
        IndexTestSupport.CountingLlm llm = new IndexTestSupport.CountingLlm(properties, db, false);
        IndexSnapshotStore failing = new IndexSnapshotStore(db) {
            @Override
            protected long writeBatchStart(BatchStart start) {
                throw new IllegalStateException("snapshot write down");
            }
        };
        ExecutorService executor = IndexTestSupport.executor();
        try {
            IndexService indexService = service(db, properties, executor,
                    new ChunkIndexer(db, llm, properties), new IndexExecutionRegistry(), failing);
            indexService.start(courseId);
            IndexJobRow job = awaitTerminal(db, courseId);
            assertEquals("FAILED", job.status());
            assertEquals("INDEX_SNAPSHOT_WRITE_FAILED", job.lastError());
            assertEquals(0, llm.calls(), "批开始快照失败时不得发起 LLM 调用");
            assertTrue(db.indexedChunkIds(courseId).isEmpty());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void stateReturns503WhenIndexStateCannotBeRead() {
        ExamHelperProperties properties = props(dir, 1);
        Db broken = new Db(properties) {
            @Override
            public synchronized com.examhelper.model.Models.IndexJobRow currentIndexJob(
                    String courseId) {
                throw new IllegalStateException("db down");
            }
        };
        broken.init();
        ExecutorService executor = IndexTestSupport.executor();
        try {
            IndexService indexService = service(broken, properties, executor,
                    new ChunkIndexer(broken, new LlmClient(properties, broken), properties),
                    new IndexExecutionRegistry(), new IndexSnapshotStore(broken));
            ApiException failure = assertThrows(ApiException.class,
                    () -> indexService.state("c-any"));
            assertEquals(503, failure.status());
            assertEquals("INDEX_STATE_UNAVAILABLE", failure.code());
            assertFalse(failure.extra().containsKey("snapshotSavedAt"));
        } finally {
            executor.shutdownNow();
        }
    }

    private static final class RecordingStore extends IndexSnapshotStore {
        private final List<Long> revisions = Collections.synchronizedList(new ArrayList<>());

        private RecordingStore(Db db) {
            super(db);
        }

        @Override
        protected long writeBatchStart(BatchStart start) {
            long revision = super.writeBatchStart(start);
            revisions.add(revision);
            return revision;
        }

        @Override
        protected long writeBatchDone(BatchDone done) {
            long revision = super.writeBatchDone(done);
            revisions.add(revision);
            return revision;
        }
    }
}