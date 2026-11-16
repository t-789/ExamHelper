package com.examhelper.index;

import com.examhelper.ingest.ImportSourceStorage;
import com.examhelper.ingest.UploadRecoveryHook;
import com.examhelper.model.Models.IndexJobRow;
import com.examhelper.model.Models.IndexRunRow;
import com.examhelper.store.Db;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 启动恢复：schema v5 迁移完成后执行一次幂等恢复。
 * 只把本进程无执行体的 RUNNING job/run 标记 INTERRUPTED，不续跑、不改写终态、
 * 不伪造用户停止生效；恢复失败按启动失败处理。
 */
@Service
public class IndexRecoveryService {

    private static final Logger log = LoggerFactory.getLogger(IndexRecoveryService.class);

    private final Db db;
    private final IndexExecutionRegistry registry;
    private final UploadRecoveryHook uploadRecovery;
    private final ImportSourceStorage sourceStorage;

    /** 测试/离线装配：不接上传会话恢复与来源对账。 */
    public IndexRecoveryService(Db db, IndexExecutionRegistry registry) {
        this(db, registry, null, null);
    }

    /** 兼容批次 6 的测试装配：只接上传会话恢复。 */
    public IndexRecoveryService(Db db, IndexExecutionRegistry registry,
                                UploadRecoveryHook uploadRecovery) {
        this(db, registry, uploadRecovery, null);
    }

    @Autowired
    public IndexRecoveryService(Db db, IndexExecutionRegistry registry,
                                UploadRecoveryHook uploadRecovery,
                                ImportSourceStorage sourceStorage) {
        this.db = db;
        this.registry = registry;
        this.uploadRecovery = uploadRecovery;
        this.sourceStorage = sourceStorage;
    }

    /** 幂等：重复执行时已无 RUNNING 记录，不产生任何写入。 */
    public void recover() {
        List<IndexJobRow> running = db.runningIndexJobs();
        List<String> recovered = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (IndexJobRow job : running) {
            if (registry.isRunning(job.courseId())) {
                continue;
            }
            IndexRunRow run = job.currentRunId() == null ? null : db.getIndexRun(job.currentRunId());
            recoverOne(job, run, now);
            recovered.add(job.courseId());
        }
        recoverRetryingDocuments();
        recoverMergingUploads();
        log.info("index recovery finished candidates={} interrupted={} courses={}",
                running.size(), recovered.size(), recovered);
    }

    private void recoverOne(IndexJobRow job, IndexRunRow run, long now) {
        if (run == null) {
            log.error("index recovery failed course={} jobId={} reason=missing-current-run",
                    job.courseId(), job.jobId());
            throw new IllegalStateException("INDEX_RECOVERY_INCONSISTENT: job=" + job.jobId()
                    + " 缺少当前 run");
        }
        MDC.put("courseId", job.courseId());
        MDC.put("jobId", job.jobId());
        MDC.put("runId", run.runId());
        try {
            db.markIndexInterrupted(job.jobId(), run.runId(), now);
            log.info("index recovery course={} jobId={} runId={} phase={} processed={}/{} "
                            + "totalFiles={} processedFiles={} mapVersion={} snapshotRevision={} "
                            + "lastError={} pendingStopReason={} fromStatus=RUNNING "
                            + "toStatus=INTERRUPTED",
                    job.courseId(), job.jobId(), run.runId(), job.phase(), job.processedChunks(),
                    job.totalChunks(), job.totalFiles(), job.processedFiles(), job.mapVersion(),
                    job.snapshotRevision(), job.lastError(), run.pendingStopReason());
        } catch (RuntimeException e) {
            log.error("index recovery failed course={} jobId={} runId={} reason={}",
                    job.courseId(), job.jobId(), run.runId(), e.toString());
            throw new IllegalStateException("INDEX_RECOVERY_FAILED: job=" + job.jobId(), e);
        } finally {
            MDC.remove("courseId");
            MDC.remove("jobId");
            MDC.remove("runId");
        }
    }

    /** 批次 7 接线：启动时把无执行体的 RETRYING 文档恢复为可重试 ERROR。 */
    protected void recoverRetryingDocuments() {
        try {
            int recovered = db.recoverRetryingDocuments(System.currentTimeMillis());
            if (recovered > 0) {
                log.info("document retry recovery retryingCount={} fromStatus=RETRYING "
                        + "toStatus=ERROR sourcePreserved=1", recovered);
            }
        } catch (RuntimeException e) {
            log.error("document retry recovery failed reason={}", e.toString());
            throw new IllegalStateException("DOCUMENT_RETRY_RECOVERY_FAILED", e);
        }
        reconcileImportSources();
    }

    /** 残留来源文件只由对账清理；删除失败不回写文档结果。 */
    private void reconcileImportSources() {
        if (sourceStorage == null) {
            return;
        }
        try {
            sourceStorage.reconcile(new HashSet<>(db.listAllRetrySourceKeys()));
        } catch (RuntimeException e) {
            log.warn("import source reconcile failed reason={}", e.toString());
        }
    }

    /** 批次 6 接线：启动时把无合并执行体的 upload_session.MERGING 恢复为可重新完成。 */
    protected void recoverMergingUploads() {
        if (uploadRecovery == null) {
            return;
        }
        try {
            uploadRecovery.recoverMergingSessions();
        } catch (RuntimeException e) {
            log.error("upload session recovery failed reason={}", e.toString());
            throw new IllegalStateException("UPLOAD_SESSION_RECOVERY_FAILED", e);
        }
    }
}