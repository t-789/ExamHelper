package com.examhelper.index;

import com.examhelper.billing.QuotaService;
import com.examhelper.billing.StopReasonArbiter;
import com.examhelper.config.AppConfig;
import com.examhelper.config.ExamHelperProperties;
import com.examhelper.config.IndexBudgetProperties;
import com.examhelper.index.IndexSnapshotStore.BatchDone;
import com.examhelper.index.IndexSnapshotStore.BatchStart;
import com.examhelper.index.IndexSnapshotStore.Phase;
import com.examhelper.ingest.CourseContentGuard;
import com.examhelper.model.DomainEnums.ControlResult;
import com.examhelper.model.DomainEnums.IndexPhase;
import com.examhelper.model.DomainEnums.IndexStatus;
import com.examhelper.model.DomainEnums.SnapshotStatus;
import com.examhelper.model.DomainEnums.StopReason;
import com.examhelper.model.Models.IndexJobRow;
import com.examhelper.model.Models.IndexRunRow;
import com.examhelper.model.Models.KnowledgeMapRow;
import com.examhelper.store.Db;
import com.examhelper.util.Json;
import com.examhelper.web.ApiException;
import com.examhelper.web.dto.IndexStartResponse;
import com.examhelper.web.dto.IndexStatusResponse;
import com.fasterxml.jackson.core.type.TypeReference;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/**
 * 索引编排：块索引 → 知识地图 → 考试蓝图。
 * job/run 状态、进度与停止候选全部以数据库为事实源；
 * 进程内登记簿只用于判断当前进程是否仍有执行体。
 */
@Service
public class IndexService {

    private static final Logger log = LoggerFactory.getLogger(IndexService.class);
    private static final String SNAPSHOT_ERROR = "INDEX_SNAPSHOT_WRITE_FAILED";

    private record IndexAdmission(String jobId, String runId, int total, int processed,
                                  int totalFiles, int processedFiles) {
    }

    private interface CapacityLease {
        void close();
    }

    private static final class RunContext {
        private final String courseId;
        private final String jobId;
        private final String runId;
        private final int baseFailedFiles;
        private final Set<String> failedDocuments = ConcurrentHashMap.newKeySet();
        private volatile String mode;
        private volatile String phase = "CHUNK_INDEX";
        private volatile int total;
        private volatile int processed;
        private volatile int skipped;
        private volatile int runProcessed;
        private volatile int failed;
        private volatile int promptTokens;
        private volatile int completionTokens;
        private volatile int totalFiles;
        private volatile int processedFiles;
        private volatile int batchIndex;
        private volatile int batchCount;
        private volatile int currentFileOverflow;
        private volatile int mapVersion;
        private volatile List<String> currentFiles = List.of();
        private volatile String lastError;
        private volatile boolean degraded;

        private RunContext(String courseId, String jobId, String runId, int total, int processed,
                           int totalFiles, int processedFiles, int baseFailedFiles, String mode) {
            this.courseId = courseId;
            this.jobId = jobId;
            this.runId = runId;
            this.total = total;
            this.processed = processed;
            this.skipped = processed;
            this.totalFiles = totalFiles;
            this.processedFiles = processedFiles;
            this.baseFailedFiles = baseFailedFiles;
            this.mode = mode;
        }
    }

    private final ChunkIndexer indexer;
    private final KnowledgeMapBuilder mapBuilder;
    private final ExamBlueprintBuilder blueprintBuilder;
    private final IndexProductValidator productValidator;
    private final Db db;
    private final QuotaService quotaService;
    private final IndexBudgetProperties indexBudget;
    private final ExamHelperProperties props;
    private final StopReasonArbiter arbiter;
    private final IndexExecutionRegistry registry;
    private final IndexSnapshotStore snapshots;
    private final ExecutorService executor;
    private final CourseContentGuard contentGuard;
    private final int concurrency;
    private final Semaphore capacity;
    private final Map<String, RunContext> contexts = new ConcurrentHashMap<>();

    @Autowired(required = false)
    private com.examhelper.practice.QuestionIndexService questionIndexService;

    @Autowired(required = false)
    private CourseIndexConsistencyService consistencyService;

    @Autowired(required = false)
    private com.examhelper.llm.LlmClient llmClient;

    @Autowired
    public IndexService(ChunkIndexer indexer, KnowledgeMapBuilder mapBuilder,
                        ExamBlueprintBuilder blueprintBuilder,
                        IndexProductValidator productValidator, Db db,
                        QuotaService quotaService, IndexBudgetProperties indexBudget,
                        ExamHelperProperties props,
                        StopReasonArbiter arbiter, IndexExecutionRegistry registry,
                        IndexSnapshotStore snapshots,
                        @Qualifier("indexExecutor") ExecutorService executor,
                        CourseContentGuard contentGuard) {
        this.indexer = indexer;
        this.mapBuilder = mapBuilder;
        this.blueprintBuilder = blueprintBuilder;
        this.productValidator = productValidator;
        this.db = db;
        this.quotaService = quotaService;
        this.indexBudget = indexBudget;
        this.props = props;
        this.arbiter = arbiter;
        this.registry = registry;
        this.snapshots = snapshots;
        this.executor = executor;
        this.contentGuard = contentGuard;
        this.concurrency = AppConfig.resolveIndexConcurrency(props);
        this.capacity = new Semaphore(this.concurrency);
    }

    /** 手工装配入口（测试/离线演示）：不接入课程内容变更准入，生产路径必须走带准入的构造。 */
    public IndexService(ChunkIndexer indexer, KnowledgeMapBuilder mapBuilder,
                        ExamBlueprintBuilder blueprintBuilder,
                        IndexProductValidator productValidator, Db db,
                        QuotaService quotaService, IndexBudgetProperties indexBudget,
                        ExamHelperProperties props,
                        StopReasonArbiter arbiter, IndexExecutionRegistry registry,
                        IndexSnapshotStore snapshots,
                        @Qualifier("indexExecutor") ExecutorService executor) {
        this(indexer, mapBuilder, blueprintBuilder, productValidator, db, quotaService,
                indexBudget, props, arbiter, registry, snapshots, executor, null);
    }

    /** 手工装配入口（测试/离线演示）：并行度取默认值，生产路径必须走带配置的构造。 */
    public IndexService(ChunkIndexer indexer, KnowledgeMapBuilder mapBuilder,
                        ExamBlueprintBuilder blueprintBuilder,
                        IndexProductValidator productValidator, Db db,
                        QuotaService quotaService, IndexBudgetProperties indexBudget,
                        StopReasonArbiter arbiter, IndexExecutionRegistry registry,
                        IndexSnapshotStore snapshots,
                        @Qualifier("indexExecutor") ExecutorService executor) {
        this(indexer, mapBuilder, blueprintBuilder, productValidator, db, quotaService,
                indexBudget, defaultProps(), arbiter, registry, snapshots, executor);
    }

    private static ExamHelperProperties defaultProps() {
        return new ExamHelperProperties("", "", null, new ExamHelperProperties.Index(1,
                AppConfig.DEFAULT_INDEX_CONCURRENCY, "auto", 1024), null, null, null, null,
                null, null, null, null);
    }

    public IndexStartResponse start(String courseId) {
        try {
            return doStart(courseId);
        } catch (ApiException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("index admission failed course={} reason={}", courseId, e.toString());
            throw new ApiException(503, "INDEX_STATE_UNAVAILABLE", "索引状态暂不可用");
        }
    }

    private IndexStartResponse doStart(String courseId) {
        String ownerId = db.getCourseOwner(courseId);
        if (registry.isRunning(courseId)) {
            throw running();
        }

        IndexJobRow current = db.currentIndexJob(courseId);
        if (current != null && "RUNNING".equals(current.status())) {
            throw running();
        }
        IndexRunRow currentRun = current == null || current.currentRunId() == null
                ? null : db.getIndexRun(current.currentRunId());
        if (isStopping(currentRun)) {
            throw new ApiException(409, "INDEX_STOPPING", "索引正在停止过程中");
        }
        assertContentStable(courseId);
        if (llmClient != null && !llmClient.available()
                && (props.llm() == null || !"true".equalsIgnoreCase(props.llm().mock()))) {
            throw new ApiException(503, "LLM_UNAVAILABLE", "模型服务不可用");
        }

        CapacityLease lease = acquireCapacity(courseId);
        boolean handedOff = false;
        try {
            quotaService.requireMin(ownerId);
            if (consistencyService != null
                    && consistencyService.status(courseId)
                    == com.examhelper.model.DomainEnums.ConsistencyStatus.REBUILD_REQUIRED) {
                consistencyService.beginRebuild(courseId);
            }
            IndexAdmission admission = db.inTransaction(() -> openIndex(courseId, ownerId));
            boolean sameJob = current != null && current.jobId().equals(admission.jobId());
            RunContext ctx = new RunContext(courseId, admission.jobId(), admission.runId(),
                    admission.total(), admission.processed(), admission.totalFiles(),
                    admission.processedFiles(), sameJob ? current.failedFiles() : 0,
                    indexer.mode());
            log.info("index run admitted course={} jobId={} runId={} total={} skipped={} "
                            + "totalFiles={} processedFiles={} resumed={}",
                    courseId, admission.jobId(), admission.runId(), admission.total(),
                    admission.processed(), admission.totalFiles(), admission.processedFiles(),
                    !sameJob ? "-" : current.currentRunId());
            registry.register(courseId, admission.runId());
            contexts.put(courseId, ctx);
            try {
                executor.submit(() -> execute(ctx, ownerId, lease));
            } catch (RuntimeException e) {
                registry.release(courseId, admission.runId());
                contexts.remove(courseId, ctx);
                writeSubmissionFailure(ctx, e);
                throw new ApiException(500, "INDEX_SUBMIT_FAILED", "索引执行器提交失败");
            }
            handedOff = true;
            return new IndexStartResponse(admission.jobId(), admission.runId(),
                    IndexStatus.RUNNING, admission.total(), admission.processed(), ctx.mode);
        } finally {
            if (!handedOff) {
                lease.close();
            }
        }
    }

    public IndexStatusResponse state(String courseId) {
        try {
            IndexJobRow job = db.currentIndexJob(courseId);
            if (job == null) {
                return idle(null);
            }
            IndexRunRow run = job.currentRunId() == null ? null : db.getIndexRun(job.currentRunId());
            return project(job, run, contexts.get(courseId), null);
        } catch (RuntimeException e) {
            log.warn("index state unavailable course={} reason={}", courseId, e.toString());
            throw new ApiException(503, "INDEX_STATE_UNAVAILABLE", "索引状态暂不可用");
        }
    }

    /** 用户停止只写持久化候选；工作线程在批次边界形成 PARTIAL。 */
    public IndexStatusResponse stop(String courseId) {
        try {
            IndexJobRow job = db.currentIndexJob(courseId);
            if (job == null) {
                return idle(ControlResult.NOT_RUNNING);
            }
            IndexRunRow run = job.currentRunId() == null
                    ? null : db.getIndexRun(job.currentRunId());
            ControlResult result = ControlResult.NOT_RUNNING;
            if (run != null) {
                result = arbiter.requestIndexStop(run.runId(), StopReason.USER_STOPPED);
                if (result == ControlResult.ACCEPTED) {
                    log.info("index stop candidate course={} jobId={} runId={} reason={} "
                                    + "accepted=1", courseId, job.jobId(), run.runId(),
                            StopReason.USER_STOPPED);
                }
            }
            IndexJobRow latestJob = db.currentIndexJob(courseId);
            IndexRunRow latest = latestJob == null || latestJob.currentRunId() == null
                    ? null : db.getIndexRun(latestJob.currentRunId());
            return project(latestJob == null ? job : latestJob, latest, contexts.get(courseId),
                    result);
        } catch (RuntimeException e) {
            log.warn("index stop unavailable course={} reason={}", courseId, e.toString());
            throw new ApiException(503, "INDEX_STATE_UNAVAILABLE", "索引状态暂不可用");
        }
    }

    /**
     * 续跑准入：同一逻辑 job 跨 run 的实际 trace 累计已达当前生效阈值时拒绝，
     * 不创建空调用 run，也不改写既有 PARTIAL + BUDGET_EXHAUSTED。
     */
    private void requireResumeBudget(String courseId) {
        IndexJobRow job = db.currentIndexJob(courseId);
        if (job == null || IndexStatus.DONE.name().equals(job.status())) {
            return;
        }
        int budget = indexBudget.taskTokenBudget();
        if (budget <= 0) {
            return;
        }
        db.reconcileIndexJobTokensUsed(job.jobId());
        IndexJobRow latest = db.getIndexJob(job.jobId());
        int used = latest == null ? 0 : latest.tokensUsed();
        if (used >= budget) {
            log.info("index resume rejected course={} jobId={} reason=INDEX_BUDGET_EXHAUSTED "
                    + "tokensUsed={} budget={}", courseId, job.jobId(), used, budget);
            throw new ApiException(409, "INDEX_BUDGET_EXHAUSTED", "索引预算已耗尽，提高预算后可继续",
                    Map.of("tokensUsed", used, "budget", budget));
        }
    }

    /** 准入与对账同事务：片段以 chunk_index 为准、文件计数按计划集合重算、
     * 用量按 job 关联 trace 累计；快照虚高不沿用、落后则修正为实际。
     */
    private IndexAdmission openIndex(String courseId, String ownerId) {
        IndexJobRow job = db.currentIndexJob(courseId);
        if (job != null && "RUNNING".equals(job.status())) {
            throw running();
        }
        if (job != null) {
            IndexRunRow running = job.currentRunId() == null
                    ? null : db.getIndexRun(job.currentRunId());
            if (isStopping(running)) {
                throw new ApiException(409, "INDEX_STOPPING", "索引正在停止过程中");
            }
        }
        int total = db.listChunks(courseId).size();
        int processed = Math.min(total, db.indexedChunkIds(courseId).size());
        int totalFiles = db.countIndexTotalFiles(courseId);
        int processedFiles = db.countIndexProcessedFiles(courseId);
        long now = System.currentTimeMillis();
        int budget = 0;
        String mode = indexer.mode();
        if (job == null) {
            String jobId = Json.id();
            String runId = Json.id();
            db.createIndexJob(jobId, courseId, ownerId, total, processed, totalFiles,
                    processedFiles, budget, mode, now);
            db.createIndexRun(runId, jobId, 1, null, processed, now);
            db.markIndexJobCurrentRun(jobId, runId, now);
            return new IndexAdmission(jobId, runId, total, processed, totalFiles, processedFiles);
        }
        if ("DONE".equals(job.status())) {
            db.retireIndexJob(job.jobId(), now);
            String jobId = Json.id();
            String runId = Json.id();
            db.createIndexJob(jobId, courseId, ownerId, total, processed, totalFiles,
                    processedFiles, budget, mode, now);
            db.createIndexRun(runId, jobId, 1, null, processed, now);
            db.markIndexJobCurrentRun(jobId, runId, now);
            return new IndexAdmission(jobId, runId, total, processed, totalFiles, processedFiles);
        }
        db.reconcileIndexJobTokensUsed(job.jobId());
        String runId = Json.id();
        int seq = db.nextIndexRunSeq(job.jobId());
        db.createIndexRun(runId, job.jobId(), seq, job.currentRunId(), processed, now);
        db.resetIndexJobForNewRun(job.jobId(), runId, total, processed, totalFiles,
                processedFiles, budget, mode, now);
        log.info("index resume plan course={} jobId={} runId={} resumedFrom={} startProcessed={} "
                        + "remaining={} totalFiles={} processedFiles={} tokensUsed={}",
                courseId, job.jobId(), runId, job.currentRunId(), processed,
                Math.max(0, total - processed), totalFiles, processedFiles,
                db.getIndexJob(job.jobId()).tokensUsed());
        return new IndexAdmission(job.jobId(), runId, total, processed, totalFiles, processedFiles);
    }

    private void execute(RunContext ctx, String ownerId, CapacityLease lease) {
        bindLogContext(ctx);
        try {
            log.info("index run start course={} jobId={} runId={} total={} skipped={} mode={}",
                    ctx.courseId, ctx.jobId, ctx.runId, ctx.total, ctx.processed, ctx.mode);
            ChunkIndexer.Result result = indexer.index(ctx.courseId, ownerId, ctx.runId,
                    listener(ctx, ownerId));
            ctx.mode = result.mode();
            reconcile(ctx);
            if (questionIndexService != null) {
                try {
                    questionIndexService.indexCourse(ctx.courseId);
                } catch (RuntimeException e) {
                    log.error("index question units failed course={} jobId={} runId={} reason={}",
                            ctx.courseId, ctx.jobId, ctx.runId, e.toString(), e);
                    fail(ctx, "QUESTION_INDEX_FAILED");
                    return;
                }
            }
            if (ctx.degraded) {
                fail(ctx, SNAPSHOT_ERROR);
                return;
            }
            if (!gate(ctx, ownerId)) {
                partial(ctx);
                return;
            }
            if (ctx.processed < ctx.total) {
                fail(ctx, "INDEX_INCOMPLETE");
                return;
            }
            if (!buildProducts(ctx, ownerId)) {
                return;
            }
            done(ctx);
        } catch (IndexSnapshotStore.SnapshotWriteException e) {
            ctx.degraded = true;
            log.error("index snapshot failed course={} jobId={} runId={} reason={}",
                    ctx.courseId, ctx.jobId, ctx.runId, e.getMessage());
            fail(ctx, SNAPSHOT_ERROR);
        } catch (Exception e) {
            log.error("index run failed course={} jobId={} runId={} reason={}",
                    ctx.courseId, ctx.jobId, ctx.runId, e.toString());
            fail(ctx, "INDEX_FAILED");
        } finally {
            registry.release(ctx.courseId, ctx.runId);
            contexts.remove(ctx.courseId, ctx);
            lease.close();
            clearLogContext();
        }
    }

    /** 产物阶段：地图与蓝图都落库且结构校验通过才允许进入 DONE。 */
    private boolean buildProducts(RunContext ctx, String ownerId) {
        ctx.phase = IndexPhase.KNOWLEDGE_MAP.name();
        snapshots.savePhase(new Phase(ctx.jobId, ctx.runId, ctx.phase, ctx.mode, now()));
        log.info("index phase course={} jobId={} runId={} phase={} processed={}/{}",
                ctx.courseId, ctx.jobId, ctx.runId, ctx.phase, ctx.processed, ctx.total);
        if (!gate(ctx, ownerId)) {
            partial(ctx);
            return false;
        }
        KnowledgeMapRow map;
        try {
            map = mapBuilder.build(ctx.courseId);
        } catch (RuntimeException e) {
            log.error("index product failed course={} jobId={} runId={} phase={} reason={}",
                    ctx.courseId, ctx.jobId, ctx.runId, ctx.phase, e.toString());
            fail(ctx, "INDEX_MAP_FAILED");
            return false;
        }
        KnowledgeMapRow persisted = db.latestKnowledgeMap(ctx.courseId);
        IndexProductValidator.Result mapCheck =
                productValidator.validateKnowledgeMap(ctx.courseId, persisted);
        if (map == null || persisted == null || persisted.version() != map.version()
                || !mapCheck.valid()) {
            String reason = mapCheck.valid() ? IndexProductValidator.MAP_INVALID : mapCheck.error();
            log.warn("index product invalid course={} jobId={} runId={} phase={} mapVersion={} "
                            + "reason={}", ctx.courseId, ctx.jobId, ctx.runId, ctx.phase,
                    map == null ? 0 : map.version(), reason);
            fail(ctx, reason);
            return false;
        }
        ctx.mapVersion = persisted.version();
        if (!gate(ctx, ownerId)) {
            partial(ctx);
            return false;
        }
        ctx.phase = IndexPhase.EXAM_BLUEPRINT.name();
        snapshots.savePhase(new Phase(ctx.jobId, ctx.runId, ctx.phase, ctx.mode, now()));
        log.info("index phase course={} jobId={} runId={} phase={} mapVersion={}",
                ctx.courseId, ctx.jobId, ctx.runId, ctx.phase, ctx.mapVersion);
        String blueprintJson;
        try {
            blueprintJson = blueprintBuilder.build(ctx.courseId);
        } catch (RuntimeException e) {
            log.error("index product failed course={} jobId={} runId={} phase={} reason={}",
                    ctx.courseId, ctx.jobId, ctx.runId, ctx.phase, e.toString());
            fail(ctx, "INDEX_EXAM_BLUEPRINT_FAILED");
            return false;
        }
        String persistedBlueprint = db.getExamBlueprint(ctx.courseId);
        IndexProductValidator.Result blueprintCheck =
                productValidator.validateExamBlueprint(ctx.courseId, persistedBlueprint);
        if (blueprintJson == null || persistedBlueprint == null || !blueprintCheck.valid()) {
            String reason = blueprintCheck.valid()
                    ? IndexProductValidator.BLUEPRINT_INVALID : blueprintCheck.error();
            log.warn("index product invalid course={} jobId={} runId={} phase={} reason={}",
                    ctx.courseId, ctx.jobId, ctx.runId, ctx.phase, reason);
            fail(ctx, reason);
            return false;
        }
        log.info("index product validated course={} jobId={} runId={} mapVersion={}",
                ctx.courseId, ctx.jobId, ctx.runId, ctx.mapVersion);
        if (!gate(ctx, ownerId)) {
            partial(ctx);
            return false;
        }
        return true;
    }

    private ChunkIndexer.ProgressListener listener(RunContext ctx, String ownerId) {
        return new ChunkIndexer.ProgressListener() {
            @Override
            public void onPlanned(int total, int skipped, int batchCount) {
                ctx.total = Math.max(0, total);
                ctx.skipped = Math.min(ctx.total, Math.max(0, skipped));
                ctx.processed = ctx.skipped;
                ctx.batchCount = Math.max(0, batchCount);
                ctx.totalFiles = db.countIndexTotalFiles(ctx.courseId);
                ctx.processedFiles = db.countIndexProcessedFiles(ctx.courseId);
                log.info("index planned course={} jobId={} runId={} total={} skipped={} "
                                + "batches={} remaining={}",
                        ctx.courseId, ctx.jobId, ctx.runId, ctx.total, ctx.skipped,
                        ctx.batchCount, Math.max(0, ctx.total - ctx.processed));
            }

            @Override
            public void onBatchStart(int batchIndex, List<String> files, int overflow) {
                ctx.batchIndex = batchIndex;
                ctx.currentFiles = files == null ? List.of() : List.copyOf(files);
                ctx.currentFileOverflow = Math.max(0, overflow);
                snapshots.saveBatchStart(new BatchStart(ctx.jobId, ctx.runId, ctx.phase,
                        batchIndex, ctx.batchCount, Json.write(ctx.currentFiles),
                        ctx.currentFileOverflow, ctx.total, ctx.processed, ctx.totalFiles,
                        ctx.processedFiles, failedFiles(ctx), now()));
            }

            @Override
            public void onBatchEnd(ChunkIndexer.Delta delta) {
                if (delta == null) {
                    return;
                }
                ctx.processed = Math.min(ctx.total,
                        Math.max(0, ctx.processed + delta.processed()));
                ctx.runProcessed += Math.max(0, delta.processed());
                ctx.failed += Math.max(0, delta.failed());
                ctx.promptTokens += Math.max(0, delta.promptTokens());
                ctx.completionTokens += Math.max(0, delta.completionTokens());
                db.addIndexJobTokensUsed(ctx.jobId,
                        Math.max(0, delta.promptTokens()) + Math.max(0, delta.completionTokens()));
                if (delta.failedDocumentIds() != null) {
                    ctx.failedDocuments.addAll(delta.failedDocumentIds());
                }
                if (delta.failed() > 0) {
                    ctx.lastError = "INDEX_LLM_FALLBACK";
                }
                ctx.totalFiles = db.countIndexTotalFiles(ctx.courseId);
                ctx.processedFiles = db.countIndexProcessedFiles(ctx.courseId);
                long revision = snapshots.saveBatchDone(new BatchDone(ctx.jobId, ctx.runId,
                        ctx.processed, ctx.totalFiles, ctx.processedFiles, failedFiles(ctx),
                        ctx.runProcessed, ctx.failed, ctx.promptTokens, ctx.completionTokens,
                        ctx.lastError, now()));
                log.info("index snapshot course={} jobId={} runId={} kind=batchDone batch={}/{} "
                                + "snapshotRevision={} processed={}/{} runProcessed={}",
                        ctx.courseId, ctx.jobId, ctx.runId, ctx.batchIndex, ctx.batchCount,
                        revision, ctx.processed, ctx.total, ctx.runProcessed);
                gate(ctx, ownerId);
            }

            @Override
            public boolean beforeBatch(int batchIndex) {
                return gate(ctx, ownerId);
            }

            @Override
            public boolean shouldStop() {
                return ctx.degraded || db.hasPendingIndexStop(ctx.runId);
            }
        };
    }

    /**
     * 索引双闸门：用户候选、日额度、逻辑 job 跨 run 累计用量与本次 run 准入预算快照。
     * 额度/预算形成的候选与 LLM 异常回退严格分离，命中后本批不再发起调用。
     */
    private boolean gate(RunContext ctx, String ownerId) {
        if (hasPendingStop(ctx)) {
            return false;
        }
        try {
            quotaService.requireMin(ownerId);
        } catch (ApiException e) {
            StopReason quotaReason = "SERVER_QUOTA_EXCEEDED".equals(e.code())
                    ? StopReason.SERVER_QUOTA_EXHAUSTED : StopReason.QUOTA_EXHAUSTED;
            ControlResult result = arbiter.requestIndexStop(ctx.runId, quotaReason);
            log.info("index stop candidate course={} jobId={} runId={} reason={} accepted={}",
                    ctx.courseId, ctx.jobId, ctx.runId, quotaReason,
                    result == ControlResult.ACCEPTED ? 1 : 0);
            return false;
        }
        return true;
    }

    private void reconcile(RunContext ctx) {
        int total = db.listChunks(ctx.courseId).size();
        int indexed = Math.min(total, db.indexedChunkIds(ctx.courseId).size());
        ctx.total = total;
        ctx.processed = indexed;
        ctx.totalFiles = db.countIndexTotalFiles(ctx.courseId);
        ctx.processedFiles = db.countIndexProcessedFiles(ctx.courseId);
        log.info("index reconcile course={} jobId={} runId={} processed={}/{} remaining={} "
                        + "runProcessed={} totalFiles={} processedFiles={} failedFiles={}",
                ctx.courseId, ctx.jobId, ctx.runId, ctx.processed, ctx.total,
                Math.max(0, ctx.total - ctx.processed), ctx.runProcessed, ctx.totalFiles,
                ctx.processedFiles, failedFiles(ctx));
    }

    private boolean hasPendingStop(RunContext ctx) {
        return db.hasPendingIndexStop(ctx.runId);
    }

    private void done(RunContext ctx) {
        finish(ctx, IndexStatus.DONE, IndexPhase.DONE, null, null, true);
    }

    private void partial(RunContext ctx) {
        String reason = db.pendingIndexStopReason(ctx.runId);
        if (reason == null || reason.isBlank()) {
            fail(ctx, "INDEX_STOP_CANDIDATE_MISSING");
            return;
        }
        finish(ctx, IndexStatus.PARTIAL, IndexPhase.STOPPED, reason, ctx.lastError, false);
    }

    private void fail(RunContext ctx, String error) {
        finish(ctx, IndexStatus.FAILED, IndexPhase.FAILED, null, error, false);
    }

    private void finish(RunContext ctx, IndexStatus status, IndexPhase phase, String stopReason,
                        String lastError, boolean mapComplete) {
        try {
            reconcile(ctx);
            String pending = db.pendingIndexStopReason(ctx.runId);
            IndexStatus effectiveStatus = pending == null ? status : IndexStatus.PARTIAL;
            IndexPhase effectivePhase = pending == null ? phase : IndexPhase.STOPPED;
            String effectiveReason = pending == null ? stopReason : pending;
            String effectiveError = lastError != null ? lastError : ctx.lastError;
            boolean effectiveMapComplete = mapComplete && pending == null;
            boolean won = db.finishIndex(ctx.runId, ctx.jobId, effectiveStatus.name(),
                    effectivePhase.name(), effectiveReason, effectiveError, ctx.processed,
                    ctx.totalFiles, ctx.processedFiles, failedFiles(ctx), ctx.runProcessed,
                    ctx.failed, ctx.promptTokens, ctx.completionTokens, ctx.mapVersion,
                    effectiveMapComplete, now());
            if (won) {
                if (status == IndexStatus.DONE && consistencyService != null) {
                    consistencyService.markCurrent(ctx.courseId, ctx.mapVersion);
                }
                log.info("index terminal course={} jobId={} runId={} status={} phase={} "
                                + "stopReason={} lastError={} processed={}/{} runProcessed={} "
                                + "mapVersion={} mapComplete={}",
                        ctx.courseId, ctx.jobId, ctx.runId, effectiveStatus, effectivePhase,
                        effectiveReason, effectiveError, ctx.processed, ctx.total,
                        ctx.runProcessed, ctx.mapVersion, effectiveMapComplete);
            } else {
                log.info("index terminal lost course={} jobId={} runId={} status={}",
                        ctx.courseId, ctx.jobId, ctx.runId, effectiveStatus);
            }
        } catch (RuntimeException e) {
            ctx.degraded = true;
            log.error("index terminal failed course={} jobId={} runId={} status={} reason={}",
                    ctx.courseId, ctx.jobId, ctx.runId, status, e.toString());
        }
    }

    private void writeSubmissionFailure(RunContext ctx, RuntimeException cause) {
        try {
            db.finishIndex(ctx.runId, ctx.jobId, IndexStatus.FAILED.name(),
                    IndexPhase.FAILED.name(), null, "INDEX_SUBMIT_FAILED", ctx.processed,
                    ctx.totalFiles, ctx.processedFiles, failedFiles(ctx), 0, 0, 0, 0, 0,
                    false, now());
            log.error("index submit failed course={} jobId={} runId={} reason={}",
                    ctx.courseId, ctx.jobId, ctx.runId, cause.toString());
        } catch (RuntimeException e) {
            log.error("index submit failure not persisted course={} runId={} reason={} "
                            + "cause={}", ctx.courseId, ctx.runId, e.toString(), cause.toString());
        }
    }

    private int failedFiles(RunContext ctx) {
        int value = ctx.baseFailedFiles + ctx.failedDocuments.size();
        return Math.max(0, Math.min(ctx.totalFiles, value));
    }

    private IndexStatusResponse project(IndexJobRow job, IndexRunRow run, RunContext ctx,
                                        ControlResult controlResult) {
        boolean runMissing = job.currentRunId() != null && run == null;
        long startedAt = run != null ? run.startedAt() : job.createdAt();
        long finishedAt = job.finishedAt() == null ? 0 : job.finishedAt();
        boolean running = IndexStatus.RUNNING.name().equals(job.status());
        long endedAt = finishedAt > 0 ? finishedAt : (running ? now() : job.updatedAt());
        long elapsedMs = Math.max(0, endedAt - startedAt);
        boolean stopRequested = run != null && running && run.stopRequested();
        return new IndexStatusResponse(
                job.jobId(), job.currentRunId() == null ? "" : job.currentRunId(),
                IndexStatus.valueOf(job.status()), IndexPhase.valueOf(job.phase()),
                job.mode() == null ? "offline" : job.mode(), startedAt, finishedAt, elapsedMs,
                job.totalChunks(), job.processedChunks(),
                run == null ? 0 : run.runProcessed(),
                run == null ? 0 : run.startProcessed(),
                run == null ? 0 : run.failedBatches(),
                job.batchIndex(), job.batchCount(), currentFiles(job.currentFilesJson()),
                run == null ? 0 : run.promptTokens(), run == null ? 0 : run.completionTokens(),
                job.mapVersion(), job.mapComplete(), stopRequested,
                stopReason(job), job.totalFiles(), job.processedFiles(), job.failedFiles(),
                job.currentFileOverflow(), true, job.snapshotRevision(),
                job.snapshotSavedAt() == null ? 0 : job.snapshotSavedAt(),
                snapshotStatus(job, ctx, runMissing), job.lastError(),
                controlResult == ControlResult.ACCEPTED, controlResult);
    }

    private static SnapshotStatus snapshotStatus(IndexJobRow job, RunContext ctx,
                                                 boolean runMissing) {
        if (runMissing) {
            return SnapshotStatus.UNAVAILABLE;
        }
        if (ctx != null && ctx.degraded) {
            return SnapshotStatus.STALE;
        }
        if (job.lastError() != null && job.lastError().startsWith(SNAPSHOT_ERROR)) {
            return SnapshotStatus.STALE;
        }
        if (job.snapshotRevision() <= 0) {
            return "RUNNING".equals(job.status()) ? SnapshotStatus.STALE : SnapshotStatus.SAVED;
        }
        return job.snapshotSavedAt() == null ? SnapshotStatus.STALE : SnapshotStatus.SAVED;
    }

    private static StopReason stopReason(IndexJobRow job) {
        if (!IndexStatus.PARTIAL.name().equals(job.status())
                || job.stopReason() == null || job.stopReason().isBlank()) {
            return null;
        }
        return StopReason.valueOf(job.stopReason());
    }

    private static List<String> currentFiles(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return Json.MAPPER.readValue(json, new TypeReference<List<String>>() {
            });
        } catch (Exception e) {
            return List.of();
        }
    }

    private static IndexStatusResponse idle(ControlResult controlResult) {
        return new IndexStatusResponse("", "", IndexStatus.IDLE, IndexPhase.IDLE, "offline",
                0, 0, 0, 0, 0, 0, 0, 0, 0, 0, List.of(), 0, 0, 0, false, false, null,
                0, 0, 0, 0, false, 0, 0, SnapshotStatus.SAVED, null, false, controlResult);
    }

    private static boolean isStopping(IndexRunRow run) {
        return run != null && "RUNNING".equals(run.status())
                && (run.pendingStopReason() != null || run.stopRequested());
    }

    private static ApiException running() {
        return new ApiException(409, "INDEX_RUNNING", "索引任务正在运行，请稍后再试");
    }

    private static void bindLogContext(RunContext ctx) {
        MDC.put("courseId", ctx.courseId);
        MDC.put("jobId", ctx.jobId);
        MDC.put("runId", ctx.runId);
    }

    private static void clearLogContext() {
        MDC.remove("courseId");
        MDC.remove("jobId");
        MDC.remove("runId");
    }

    private static long now() {
        return System.currentTimeMillis();
    }

    /** 健康与并行验收：当前进程实际登记的执行体数量。 */
    public int activeIndexCount() {
        return registry.activeCount();
    }

    /** 健康与并行验收：生效的索引并行度（非法配置已回退）。 */
    public int indexConcurrency() {
        return concurrency;
    }

    /** 有界执行器使用 SynchronousQueue，不存在等待队列。 */
    public int indexQueueCount() {
        return 0;
    }

    /**
     * 容量许可：与数据库准入、执行器提交成对收尾。
     * 满载立即拒绝，不排队、不创建第二条 RUNNING 记录；任一步失败都由调用方 finally 释放。
     */
    private CapacityLease acquireCapacity(String courseId) {
        if (!capacity.tryAcquire()) {
            int active = registry.activeCount();
            log.warn("index capacity rejected course={} activeIndexCount={} indexConcurrency={} "
                            + "indexQueueCount=0 retryAfterSeconds=1",
                    courseId, active, concurrency);
            throw new ApiException(429, "INDEX_CAPACITY_EXCEEDED", "索引并发已满，请稍后重试",
                    Map.of("activeIndexCount", active, "indexConcurrency", concurrency,
                            "indexQueueCount", 0, "retryAfterSeconds", 1));
        }
        AtomicBoolean released = new AtomicBoolean();
        return () -> {
            if (released.compareAndSet(false, true)) {
                capacity.release();
            }
        };
    }

    /** 课程内容变更准入：导入/重试进行中时拒绝启动索引；手工装配测试可跳过。 */
    private void assertContentStable(String courseId) {
        if (contentGuard != null) {
            contentGuard.assertStable(courseId);
        }
    }
}