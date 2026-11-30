package com.examhelper.index;

import com.examhelper.config.ExamHelperProperties;
import com.examhelper.ingest.Chunker;
import com.examhelper.index.IndexBatchCommitter.ChunkIndexChange;
import com.examhelper.llm.LlmClient;
import com.examhelper.llm.SchemaValidator;
import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.store.Db;
import com.examhelper.util.Json;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 块级索引：批量调用 flash 生成摘要/知识点/优先级；无 Key 或失败时回退规则摘要。
 * 一批片段先在内存形成变更，再由 {@link IndexBatchCommitter} 单事务提交；
 * 已索引的块不重复处理，支持增量与断点续跑。
 */
@Component
public class ChunkIndexer {

    private static final Logger log = LoggerFactory.getLogger(ChunkIndexer.class);

    private static final String SYSTEM = """
            你是课程资料索引助手。为每个材料片段生成紧凑摘要、知识点标签与优先级。
            只输出 JSON：{"items":[{"chunkId":"原样返回","summary":"不超过80字",
            "knowledgePoints":["知识点1","知识点2"],"priority":"必会|常考|了解|查表定位"}]}
            不得编造片段中没有的内容。""";

    public interface ProgressListener {
        default void onPlanned(int total, int skipped, int batchCount) {
        }

        default void onBatchStart(int batchIndex, List<String> files) {
        }

        /** 批开始持久化回调：异常必须向上传播，不得被当作展示失败吞掉。 */
        default void onBatchStart(int batchIndex, List<String> files, int overflow) {
            onBatchStart(batchIndex, files);
        }

        /** 批完成持久化回调：本批成果已提交后写快照，异常必须向上传播。 */
        default void onBatchEnd(Delta delta) {
        }

        /**
         * 批开始前读取持久化停止候选及用户/服务器日额度。
         * 返回 false 表示本批不得再发起 LLM 调用，于批次边界停止。
         */
        default boolean beforeBatch(int batchIndex) {
            return true;
        }

        default boolean shouldStop() {
            return false;
        }

        default int maxBatchConcurrency(int configured) {
            return configured;
        }
    }

    public record Delta(int processed, int failed, int promptTokens, int completionTokens,
                        Set<String> failedDocumentIds) {
        public Delta(int processed, int failed, int promptTokens, int completionTokens) {
            this(processed, failed, promptTokens, completionTokens, Set.of());
        }
    }

    private record FilePlan(List<String> preview, int overflow) {
    }

    private static final ProgressListener NOOP = new ProgressListener() {
    };

    public record Result(String mode, int total, int indexed, int skipped, int failed,
                         int promptTokens, int completionTokens, boolean stopped) {
        public Result(String mode, int total, int indexed, int skipped, int failed,
                      int promptTokens, int completionTokens) {
            this(mode, total, indexed, skipped, failed, promptTokens, completionTokens, false);
        }
    }

    private final Db db;
    private final LlmClient llm;
    private final ExamHelperProperties props;
    private final IndexBatchCommitter committer;

    public ChunkIndexer(Db db, LlmClient llm, ExamHelperProperties props) {
        this(db, llm, props, new IndexBatchCommitter(db));
    }

    @Autowired
    public ChunkIndexer(Db db, LlmClient llm, ExamHelperProperties props,
                        IndexBatchCommitter committer) {
        this.db = db;
        this.llm = llm;
        this.props = props;
        this.committer = committer;
    }

    public Result index(String courseId) {
        return index(courseId, null, null, NOOP);
    }

    public String mode() {
        return llm.available() && !"false".equalsIgnoreCase(props.index().llmEnabled())
                ? "llm" : "offline";
    }

    public Result index(String courseId, String ownerId) {
        return index(courseId, ownerId, null, NOOP);
    }

    public Result index(String courseId, String ownerId, ProgressListener listener) {
        return index(courseId, ownerId, null, listener);
    }

    public Result index(String courseId, String ownerId, String indexRunId,
                        ProgressListener listener) {
        ProgressListener progress = listener == null ? NOOP : listener;
        List<ChunkRow> chunks = db.listChunks(courseId);
        Set<String> done = db.indexedChunkIds(courseId);
        List<ChunkRow> todo = new ArrayList<>();
        for (ChunkRow c : chunks) {
            if (!done.contains(c.id())) {
                todo.add(c);
            }
        }
        boolean useLlm = llm.available() && !"false".equalsIgnoreCase(props.index().llmEnabled());
        int batchSize = Math.max(1, props.index().batchSize());
        int batchCount = todo.isEmpty() ? 0 : (todo.size() + batchSize - 1) / batchSize;
        Map<String, String> pathByDocument = new HashMap<>();
        for (DocumentRow document : db.listDocuments(courseId)) {
            pathByDocument.put(document.id(), document.relPath());
        }
        notifyPlanned(progress, chunks.size(), chunks.size() - todo.size(), batchCount);

        int indexed = 0;
        int failed = 0;
        int promptTokens = 0;
        int completionTokens = 0;
        boolean stopped = false;
        int configuredConcurrency = props.index() == null ? 1 : props.index().batchConcurrency();
        int clamped = Math.max(1, Math.min(8, configuredConcurrency <= 0 ? 1 : configuredConcurrency));
        int effectiveWorkers = useLlm && batchCount > 1
                ? Math.max(1, Math.min(clamped, progress.maxBatchConcurrency(clamped)))
                : 1;

        if (effectiveWorkers <= 1) {
            int batchIndex = 0;
            for (int from = 0; from < todo.size(); from += batchSize) {
                batchIndex++;
                if (!beforeBatch(progress, batchIndex) || shouldStop(progress)) {
                    stopped = true;
                    log.info("index batch stop course={} {} batch={}/{} processed={} reason=candidate",
                            courseId, context(indexRunId), batchIndex, batchCount,
                            chunks.size() - todo.size() + indexed);
                    break;
                }
                List<ChunkRow> batch = todo.subList(from, Math.min(todo.size(), from + batchSize));
                FilePlan plan = currentFiles(batch, pathByDocument);
                notifyBatchStart(progress, batchIndex, plan.preview(), plan.overflow());
                log.info("index batch start course={} {} batch={}/{} chunks={} files={}",
                        courseId, context(indexRunId), batchIndex, batchCount, batch.size(),
                        summarize(plan));

                BatchOutcome outcome = processBatch(courseId, ownerId, indexRunId, useLlm,
                        batchIndex, batchCount, batch, plan);
                promptTokens += outcome.promptTokens();
                completionTokens += outcome.completionTokens();
                failed += outcome.failed();
                committer.commit(outcome.changes());
                indexed += outcome.changes().size();
                notifyBatchEnd(progress, outcome.delta());
            }
        } else {
            int totalBatches = batchCount;
            java.util.concurrent.atomic.AtomicInteger threadSeq =
                    new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.ExecutorService pool =
                    java.util.concurrent.Executors.newFixedThreadPool(effectiveWorkers, r -> {
                        Thread t = new Thread(r, "examhelper-index-batch-"
                                + threadSeq.incrementAndGet());
                        t.setDaemon(true);
                        return t;
                    });
            try {
                java.util.concurrent.CompletionService<BatchOutcome> ecs =
                        new java.util.concurrent.ExecutorCompletionService<>(pool);
                Map<Integer, List<ChunkRow>> activeBatches = new java.util.LinkedHashMap<>();
                Map<Integer, java.util.concurrent.Future<BatchOutcome>> futures =
                        new java.util.LinkedHashMap<>();
                int nextBatchIndex = 0;
                int from = 0;
                Map<String, String> parentMdc = MDC.getCopyOfContextMap();

                while (from < todo.size() && !stopped) {
                    if (activeBatches.size() >= effectiveWorkers) {
                        BatchOutcome outcome = takeCompleted(ecs);
                        activeBatches.remove(outcome.batchIndex());
                        futures.remove(outcome.batchIndex());
                        promptTokens += outcome.promptTokens();
                        completionTokens += outcome.completionTokens();
                        failed += outcome.failed();
                        committer.commit(outcome.changes());
                        indexed += outcome.changes().size();
                        notifyBatchEnd(progress, outcome.delta());
                    }
                    nextBatchIndex++;
                    if (!beforeBatch(progress, nextBatchIndex) || shouldStop(progress)) {
                        stopped = true;
                        log.info("index batch stop course={} {} batch={}/{} processed={} reason=candidate",
                                courseId, context(indexRunId), nextBatchIndex, totalBatches,
                                chunks.size() - todo.size() + indexed);
                        break;
                    }
                    List<ChunkRow> batch = List.copyOf(
                            todo.subList(from, Math.min(todo.size(), from + batchSize)));
                    from += batchSize;
                    FilePlan plan = currentFiles(batch, pathByDocument);
                    activeBatches.put(nextBatchIndex, batch);
                    FilePlan combinedPlan = combinedActiveFiles(activeBatches, pathByDocument);
                    notifyBatchStart(progress, nextBatchIndex,
                            combinedPlan.preview(), combinedPlan.overflow());
                    log.info("index batch start course={} {} batch={}/{} chunks={} files={}",
                            courseId, context(indexRunId), nextBatchIndex, totalBatches,
                            batch.size(), summarize(plan));

                    int submittedBatchIndex = nextBatchIndex;
                    java.util.concurrent.Future<BatchOutcome> future = ecs.submit(() -> {
                        Map<String, String> prev = MDC.getCopyOfContextMap();
                        if (parentMdc != null) {
                            MDC.setContextMap(parentMdc);
                        } else {
                            MDC.clear();
                        }
                        try {
                            return processBatch(courseId, ownerId, indexRunId, true,
                                    submittedBatchIndex, totalBatches, batch, plan);
                        } finally {
                            if (prev != null) {
                                MDC.setContextMap(prev);
                            } else {
                                MDC.clear();
                            }
                        }
                    });
                    futures.put(submittedBatchIndex, future);
                }

                while (!activeBatches.isEmpty()) {
                    BatchOutcome outcome = takeCompleted(ecs);
                    activeBatches.remove(outcome.batchIndex());
                    futures.remove(outcome.batchIndex());
                    promptTokens += outcome.promptTokens();
                    completionTokens += outcome.completionTokens();
                    failed += outcome.failed();
                    committer.commit(outcome.changes());
                    indexed += outcome.changes().size();
                    notifyBatchEnd(progress, outcome.delta());
                }
            } catch (RuntimeException e) {
                pool.shutdownNow();
                throw e;
            } finally {
                pool.shutdownNow();
            }
        }
        return new Result(useLlm ? "llm" : "offline", chunks.size(), indexed,
                chunks.size() - todo.size(), failed, promptTokens, completionTokens, stopped);
    }

    private record BatchOutcome(int batchIndex, List<ChunkIndexChange> changes, Delta delta,
                                int promptTokens, int completionTokens, int failed) {
    }

    private BatchOutcome processBatch(String courseId, String ownerId, String indexRunId,
                                      boolean useLlm, int batchIndex, int batchCount,
                                      List<ChunkRow> batch, FilePlan plan) {
        int deltaFailed = 0;
        int batchPromptTokens = 0;
        int batchCompletionTokens = 0;
        Set<String> failedDocuments = new java.util.LinkedHashSet<>();
        List<ChunkIndexChange> changes;
        if (useLlm) {
            try {
                LlmClient.LlmResult result = llm.chat(ownerId, indexRunId,
                        "course:" + courseId, "Indexer", null, "flash", SYSTEM,
                        buildUser(batch), true, 0);
                batchPromptTokens = result.promptTokens();
                batchCompletionTokens = result.completionTokens();
                changes = llmChanges(batch, result.content());
                log.info("index batch done course={} {} batch={}/{} chunks={} indexed={} files={}",
                        courseId, context(indexRunId), batchIndex, batchCount, batch.size(),
                        changes.size(), summarize(plan));
            } catch (Exception e) {
                deltaFailed = 1;
                for (ChunkRow c : batch) {
                    failedDocuments.add(c.documentId());
                }
                changes = ruleChanges(batch);
                log.warn("index batch failed course={} {} batch={}/{} files={} reason={}",
                        courseId, context(indexRunId), batchIndex, batchCount,
                        summarize(plan), abbreviate(e.toString()));
            }
        } else {
            changes = ruleChanges(batch);
            log.info("index batch done course={} {} batch={}/{} chunks={} mode=rule files={}",
                    courseId, context(indexRunId), batchIndex, batchCount, batch.size(),
                    summarize(plan));
        }
        Delta delta = new Delta(changes.size(), deltaFailed, batchPromptTokens,
                batchCompletionTokens, failedDocuments);
        return new BatchOutcome(batchIndex, changes, delta, batchPromptTokens,
                batchCompletionTokens, deltaFailed);
    }

    private static BatchOutcome takeCompleted(
            java.util.concurrent.CompletionService<BatchOutcome> ecs) {
        try {
            return ecs.take().get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("索引并行批处理被中断", e);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException("索引并行批处理异常", cause);
        }
    }

    private static FilePlan combinedActiveFiles(Map<Integer, List<ChunkRow>> activeBatches,
                                                Map<String, String> pathByDocument) {
        Set<String> files = new java.util.LinkedHashSet<>();
        for (List<ChunkRow> batch : activeBatches.values()) {
            for (ChunkRow chunk : batch) {
                String path = pathByDocument.get(chunk.documentId());
                if (path != null && !path.isBlank()) {
                    files.add(path);
                }
            }
        }
        List<String> preview = files.stream().limit(3).toList();
        return new FilePlan(List.copyOf(preview), Math.max(0, files.size() - preview.size()));
    }

    private static FilePlan currentFiles(List<ChunkRow> batch, Map<String, String> pathByDocument) {
        Set<String> files = new LinkedHashSet<>();
        for (ChunkRow chunk : batch) {
            String path = pathByDocument.get(chunk.documentId());
            if (path != null && !path.isBlank()) {
                files.add(path);
            }
        }
        List<String> preview = files.stream().limit(3).toList();
        return new FilePlan(List.copyOf(preview), Math.max(0, files.size() - preview.size()));
    }

    private static String summarize(FilePlan plan) {
        if (plan.preview().isEmpty()) {
            return "-";
        }
        String joined = String.join(",", plan.preview());
        int total = plan.preview().size() + plan.overflow();
        return plan.overflow() > 0 ? joined + " 等 " + total + " 个文件" : joined;
    }

    /** 日志上下文：jobId 由索引编排层写入 MDC，runId 以实际执行 run 为准。 */
    private static String context(String indexRunId) {
        String jobId = MDC.get("jobId");
        String runId = MDC.get("runId");
        return "jobId=" + (jobId == null ? "-" : jobId)
                + " runId=" + (runId == null ? (indexRunId == null ? "-" : indexRunId) : runId);
    }

    private static String abbreviate(String value) {
        if (value == null) {
            return "-";
        }
        return value.length() <= 240 ? value : value.substring(0, 240) + "...";
    }

    private static void notifyPlanned(ProgressListener listener, int total, int skipped, int batchCount) {
        try {
            listener.onPlanned(total, skipped, batchCount);
        } catch (RuntimeException e) {
            log.warn("index progress onPlanned failed", e);
        }
    }

    private static void notifyBatchStart(ProgressListener listener, int batchIndex,
                                         List<String> files, int overflow) {
        listener.onBatchStart(batchIndex, files, overflow);
    }

    private static void notifyBatchEnd(ProgressListener listener, Delta delta) {
        listener.onBatchEnd(delta);
    }

    private static boolean shouldStop(ProgressListener listener) {
        return listener.shouldStop();
    }

    private static boolean beforeBatch(ProgressListener listener, int batchIndex) {
        return listener.beforeBatch(batchIndex);
    }

    private String buildUser(List<ChunkRow> batch) {
        StringBuilder sb = new StringBuilder("课程片段如下，请逐条索引：\n");
        for (ChunkRow c : batch) {
            sb.append("\nchunkId=").append(c.id())
                    .append("，定位=").append(c.locKind()).append(" ").append(c.locStart())
                    .append("，标题=").append(c.headingPath()).append("\n");
            String text = c.text() == null ? "" : c.text();
            sb.append(text.length() > 800 ? text.substring(0, 800) : text).append("\n");
        }
        return sb.toString();
    }

    private List<ChunkIndexChange> llmChanges(List<ChunkRow> batch, String content) {
        JsonNode root = SchemaValidator.parseObject(content);
        Map<String, ChunkRow> byId = new HashMap<>();
        batch.forEach(c -> byId.put(c.id(), c));
        List<ChunkIndexChange> changes = new ArrayList<>();
        JsonNode items = root.path("items");
        int index = 0;
        for (JsonNode item : items) {
            ChunkRow chunk = byId.get(item.path("chunkId").asText(""));
            if (chunk == null && index < batch.size()) {
                chunk = batch.get(index);
            }
            index++;
            if (chunk == null) {
                continue;
            }
            SchemaValidator.Validation validation = SchemaValidator.validateChunkIndex(item);
            if (!validation.valid()) {
                changes.add(ruleChange(chunk));
                continue;
            }
            String summary = item.path("summary").asText("").strip();
            String priority = item.path("priority").asText("了解");
            changes.add(new ChunkIndexChange(chunk.id(), summary,
                    Json.write(item.path("knowledgePoints")), priority, "LLM"));
        }
        if (changes.isEmpty()) {
            return ruleChanges(batch);
        }
        return changes;
    }

    private static List<ChunkIndexChange> ruleChanges(List<ChunkRow> batch) {
        List<ChunkIndexChange> changes = new ArrayList<>();
        for (ChunkRow chunk : batch) {
            changes.add(ruleChange(chunk));
        }
        return changes;
    }

    public void applyRule(ChunkRow chunk) {
        committer.commit(List.of(ruleChange(chunk)));
    }

    private static ChunkIndexChange ruleChange(ChunkRow chunk) {
        String summary = chunk.summary();
        if (summary == null || summary.isBlank()) {
            summary = Chunker.summarize(chunk.text() == null ? "" : chunk.text());
        }
        String priority = chunk.priority() == null || chunk.priority().isBlank()
                ? "了解" : chunk.priority();
        if (!SchemaValidator.PRIORITIES.contains(priority)) {
            priority = "了解";
        }
        List<String> points = new ArrayList<>();
        for (String line : (chunk.text() == null ? "" : chunk.text()).split("\n")) {
            String s = line.strip();
            if (s.length() >= 8 && s.length() <= 80 && !points.contains(s)) {
                points.add(s);
            }
            if (points.size() >= 3) {
                break;
            }
        }
        return new ChunkIndexChange(chunk.id(), summary, Json.write(points), priority, "RULE");
    }

    /** 供索引 API 预检：返回尚未索引的块数。 */
    public int pending(String courseId) {
        Set<String> done = db.indexedChunkIds(courseId);
        int count = 0;
        for (ChunkRow c : db.listChunks(courseId)) {
            if (!done.contains(c.id())) {
                count++;
            }
        }
        return count;
    }
}
