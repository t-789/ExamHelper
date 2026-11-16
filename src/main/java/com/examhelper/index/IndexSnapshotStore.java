package com.examhelper.index;

import com.examhelper.store.Db;
import org.springframework.stereotype.Component;

/**
 * 索引快照写入：独立有限重试，不重放已完成的 LLM 调用。
 * 重试仍失败时抛出 {@link SnapshotWriteException}，由编排层停止后续批次并落 FAILED。
 */
@Component
public class IndexSnapshotStore {

    private static final int MAX_ATTEMPTS = 3;

    public static class SnapshotWriteException extends RuntimeException {
        public SnapshotWriteException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public record BatchStart(String jobId, String runId, String phase, int batchIndex,
                             int batchCount, String currentFilesJson, int currentFileOverflow,
                             int totalChunks, int processedChunks, int totalFiles,
                             int processedFiles, int failedFiles, long now) {
    }

    public record BatchDone(String jobId, String runId, int processedChunks, int totalFiles,
                            int processedFiles, int failedFiles, int runProcessed,
                            int failedBatches, int promptTokens, int completionTokens,
                            String lastError, long now) {
    }

    public record Phase(String jobId, String runId, String phase, String mode, long now) {
    }

    private final Db db;

    public IndexSnapshotStore(Db db) {
        this.db = db;
    }

    public long saveBatchStart(BatchStart start) {
        return retry(() -> writeBatchStart(start));
    }

    public long saveBatchDone(BatchDone done) {
        return retry(() -> writeBatchDone(done));
    }

    public void savePhase(Phase phase) {
        retry(() -> {
            writePhase(phase);
            return 0L;
        });
    }

    protected long writeBatchStart(BatchStart start) {
        return db.saveIndexBatchStart(start.jobId(), start.runId(), start.phase(),
                start.batchIndex(), start.batchCount(), start.currentFilesJson(),
                start.currentFileOverflow(), start.totalChunks(), start.processedChunks(),
                start.totalFiles(), start.processedFiles(), start.failedFiles(), start.now());
    }

    protected long writeBatchDone(BatchDone done) {
        return db.saveIndexBatchDone(done.jobId(), done.runId(), done.processedChunks(),
                done.totalFiles(), done.processedFiles(), done.failedFiles(),
                done.runProcessed(), done.failedBatches(), done.promptTokens(),
                done.completionTokens(), done.lastError(), done.now());
    }

    protected void writePhase(Phase phase) {
        db.saveIndexPhase(phase.jobId(), phase.runId(), phase.phase(), phase.mode(), phase.now());
    }

    private <T> T retry(SupplierWithException<T> write) {
        RuntimeException last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                return write.get();
            } catch (RuntimeException e) {
                last = e;
                if (attempt < MAX_ATTEMPTS) {
                    sleep(50L * attempt);
                }
            }
        }
        throw new SnapshotWriteException("INDEX_SNAPSHOT_WRITE_FAILED", last);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @FunctionalInterface
    private interface SupplierWithException<T> {
        T get();
    }
}