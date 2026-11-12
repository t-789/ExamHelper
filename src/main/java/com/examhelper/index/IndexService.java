package com.examhelper.index;

import com.examhelper.billing.QuotaService;
import com.examhelper.model.Models.KnowledgeMapRow;
import com.examhelper.store.Db;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/** 索引编排：块索引 → 知识地图 → 考试蓝图，异步执行并暴露运行中进度。 */
@Service
public class IndexService {

    private static final Logger log = LoggerFactory.getLogger(IndexService.class);

    public record IndexState(String jobId, String status, String phase, int total, int processed,
                             int runProcessed, int skipped, int failed, int promptTokens,
                             int completionTokens, int mapVersion, String mode, long startedAt,
                             long finishedAt, List<String> currentFiles, int batchIndex,
                             int batchCount, long elapsedMs, boolean mapComplete,
                             boolean stopRequested, String stopReason) {
    }

    private static final class IndexJob {
        private final String courseId;
        private final String jobId;
        private final long startedAt;
        private volatile String status = "RUNNING";
        private volatile String phase = "CHUNK_INDEX";
        private volatile boolean stopRequested;
        private volatile String stopReason;
        private final AtomicInteger total = new AtomicInteger();
        private final AtomicInteger processed = new AtomicInteger();
        private final AtomicInteger runProcessed = new AtomicInteger();
        private final AtomicInteger skipped = new AtomicInteger();
        private final AtomicInteger failed = new AtomicInteger();
        private final AtomicLong promptTokens = new AtomicLong();
        private final AtomicLong completionTokens = new AtomicLong();
        private volatile List<String> currentFiles = List.of();
        private volatile int batchIndex;
        private volatile int batchCount;
        private volatile boolean mapComplete;
        private volatile int mapVersion;
        private volatile String mode = "offline";
        private volatile long finishedAt;

        private IndexJob(String courseId, String jobId, long startedAt) {
            this.courseId = courseId;
            this.jobId = jobId;
            this.startedAt = startedAt;
        }

        private IndexState snapshot() {
            int totalValue = Math.max(0, total.get());
            int processedValue = Math.min(totalValue, Math.max(0, processed.get()));
            long end = finishedAt > 0 ? finishedAt : System.currentTimeMillis();
            long elapsed = Math.max(0, end - startedAt);
            return new IndexState(jobId, status, phase, totalValue, processedValue,
                    Math.max(0, runProcessed.get()), Math.max(0, skipped.get()),
                    Math.max(0, failed.get()), (int) Math.max(0, promptTokens.get()),
                    (int) Math.max(0, completionTokens.get()), mapVersion, mode, startedAt,
                    finishedAt, List.copyOf(currentFiles), batchIndex, batchCount, elapsed,
                    mapComplete, stopRequested, stopReason);
        }
    }

    private final ChunkIndexer indexer;
    private final KnowledgeMapBuilder mapBuilder;
    private final ExamBlueprintBuilder blueprintBuilder;
    private final Db db;
    private final QuotaService quotaService;
    private final ExecutorService executor;
    private final Map<String, IndexJob> states = new ConcurrentHashMap<>();

    public IndexService(ChunkIndexer indexer, KnowledgeMapBuilder mapBuilder,
                        ExamBlueprintBuilder blueprintBuilder, Db db, QuotaService quotaService,
                        @Qualifier("indexExecutor") ExecutorService executor) {
        this.indexer = indexer;
        this.mapBuilder = mapBuilder;
        this.blueprintBuilder = blueprintBuilder;
        this.db = db;
        this.quotaService = quotaService;
        this.executor = executor;
    }

    public IndexState state(String courseId) {
        IndexJob job = states.get(courseId);
        return job == null ? idleState() : job.snapshot();
    }

    private static IndexState idleState() {
        return new IndexState("", "IDLE", "IDLE", 0, 0, 0, 0, 0, 0, 0, 0,
                "offline", 0, 0, List.of(), 0, 0, 0, false, false, null);
    }

    public synchronized IndexState start(String courseId) {
        IndexJob current = states.get(courseId);
        if (current != null && "RUNNING".equals(current.status)) {
            throw new IllegalStateException("INDEX_RUNNING");
        }
        String ownerId = db.getCourseOwner(courseId);
        quotaService.requireMin(ownerId);
        long now = System.currentTimeMillis();
        IndexJob job = new IndexJob(courseId, com.examhelper.util.Json.id(), now);
        int total = db.listChunks(courseId).size();
        int skipped = Math.min(total, db.indexedChunkIds(courseId).size());
        job.total.set(total);
        job.skipped.set(skipped);
        job.processed.set(skipped);
        job.mode = indexer.mode();
        states.put(courseId, job);
        executor.submit(() -> run(job, ownerId));
        return job.snapshot();
    }

    /** 只置内存停止标记；当前批次完成后由工作线程写入 PARTIAL。 */
    public IndexState stop(String courseId) {
        IndexJob job = states.get(courseId);
        if (job != null && "RUNNING".equals(job.status)) {
            job.stopRequested = true;
        }
        return state(courseId);
    }

    private void run(IndexJob job, String ownerId) {
        try {
            ChunkIndexer.Result index = indexer.index(job.courseId, ownerId, listener(job));
            job.mode = index.mode();
            if (job.stopRequested) {
                partial(job, false);
                return;
            }
            job.phase = "KNOWLEDGE_MAP";
            if (job.stopRequested) {
                partial(job, false);
                return;
            }
            KnowledgeMapRow map = mapBuilder.build(job.courseId);
            job.mapVersion = map == null ? 0 : map.version();
            job.mapComplete = true;
            if (job.stopRequested) {
                partial(job, true);
                return;
            }
            job.phase = "EXAM_BLUEPRINT";
            blueprintBuilder.build(job.courseId);
            if (job.stopRequested) {
                partial(job, true);
                return;
            }
            job.status = "DONE";
            job.phase = "DONE";
            job.finishedAt = System.currentTimeMillis();
            log.info("索引完成 course={} chunks={} indexed={} runProcessed={} mode={}",
                    job.courseId, index.total(), index.indexed(), job.runProcessed.get(),
                    index.mode());
        } catch (Exception e) {
            log.error("索引失败 course={}", job.courseId, e);
            job.status = "FAILED";
            job.phase = "FAILED";
            job.finishedAt = System.currentTimeMillis();
        }
    }

    private void partial(IndexJob job, boolean mapComplete) {
        job.status = "PARTIAL";
        job.phase = "STOPPED";
        job.stopReason = "USER_STOPPED";
        job.mapComplete = mapComplete;
        job.finishedAt = System.currentTimeMillis();
        log.info("索引已停止 course={} processed={}/{} runProcessed={}",
                job.courseId, job.processed.get(), job.total.get(), job.runProcessed.get());
    }

    private ChunkIndexer.ProgressListener listener(IndexJob job) {
        return new ChunkIndexer.ProgressListener() {
            @Override
            public void onPlanned(int total, int skipped, int batchCount) {
                job.total.set(total);
                job.skipped.set(skipped);
                job.processed.set(Math.min(total, skipped));
                job.batchCount = batchCount;
            }

            @Override
            public void onBatchStart(int batchIndex, List<String> files) {
                job.batchIndex = batchIndex;
                job.currentFiles = files == null ? List.of() : List.copyOf(files);
            }

            @Override
            public void onBatchEnd(ChunkIndexer.Delta delta) {
                if (delta == null) {
                    return;
                }
                job.processed.updateAndGet(value ->
                        Math.min(job.total.get(), Math.max(0, value + delta.processed())));
                job.runProcessed.addAndGet(Math.max(0, delta.processed()));
                job.failed.addAndGet(Math.max(0, delta.failed()));
                job.promptTokens.addAndGet(Math.max(0, delta.promptTokens()));
                job.completionTokens.addAndGet(Math.max(0, delta.completionTokens()));
            }

            @Override
            public boolean shouldStop() {
                return job.stopRequested;
            }
        };
    }
}