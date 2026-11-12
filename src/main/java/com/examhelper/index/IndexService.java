package com.examhelper.index;

import com.examhelper.billing.QuotaService;
import com.examhelper.model.Models.KnowledgeMapRow;
import com.examhelper.store.Db;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/** 索引编排：块索引 → 知识地图 → 考试蓝图，异步执行并暴露进度。 */
@Service
public class IndexService {

    private static final Logger log = LoggerFactory.getLogger(IndexService.class);

    public record IndexState(String jobId, String status, String phase, int total,
                             int processed, int failed, int promptTokens, int completionTokens,
                             int mapVersion, String mode, long startedAt, long finishedAt) {
    }

    private final ChunkIndexer indexer;
    private final KnowledgeMapBuilder mapBuilder;
    private final ExamBlueprintBuilder blueprintBuilder;
    private final Db db;
    private final QuotaService quotaService;
    private final ExecutorService executor;
    private final Map<String, IndexState> states = new ConcurrentHashMap<>();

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
        return states.getOrDefault(courseId,
                new IndexState("", "IDLE", "IDLE", 0, 0, 0, 0, 0, 0, "offline", 0, 0));
    }

    public synchronized IndexState start(String courseId) {
        IndexState current = states.get(courseId);
        if (current != null && "RUNNING".equals(current.status())) {
            throw new IllegalStateException("INDEX_RUNNING");
        }
        String ownerId = db.getCourseOwner(courseId);
        quotaService.requireMin(ownerId);
        long now = System.currentTimeMillis();
        String jobId = com.examhelper.util.Json.id();
        states.put(courseId, new IndexState(jobId, "RUNNING", "INDEXING", 0, 0, 0, 0, 0,
                0, "offline", now, 0));
        executor.submit(() -> run(courseId, jobId, ownerId));
        return states.get(courseId);
    }

    private void run(String courseId, String jobId, String ownerId) {
        try {
            ChunkIndexer.Result index = indexer.index(courseId, ownerId);
            KnowledgeMapRow map = mapBuilder.build(courseId);
            blueprintBuilder.build(courseId);
            IndexState state = states.get(courseId);
            if (state == null || !jobId.equals(state.jobId())) {
                return;
            }
            states.put(courseId, new IndexState(jobId, "DONE", "DONE", index.total(),
                    index.indexed() + index.skipped(), index.failed(), index.promptTokens(),
                    index.completionTokens(), map == null ? 0 : map.version(), index.mode(),
                    state.startedAt(), System.currentTimeMillis()));
            log.info("索引完成 course={} chunks={} indexed={} mode={}",
                    courseId, index.total(), index.indexed(), index.mode());
        } catch (Exception e) {
            log.error("索引失败 course={}", courseId, e);
            IndexState state = states.get(courseId);
            long started = state == null ? System.currentTimeMillis() : state.startedAt();
            states.put(courseId, new IndexState(jobId, "FAILED", "FAILED", 0, 0, 0, 0, 0,
                    0, "offline", started, System.currentTimeMillis()));
        }
    }
}