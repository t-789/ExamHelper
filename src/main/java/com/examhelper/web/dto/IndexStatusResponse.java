package com.examhelper.web.dto;

import com.examhelper.model.DomainEnums.ControlResult;
import com.examhelper.model.DomainEnums.IndexPhase;
import com.examhelper.model.DomainEnums.IndexStatus;
import com.examhelper.model.DomainEnums.SnapshotStatus;
import com.examhelper.model.DomainEnums.StopReason;
import java.util.List;

/** 索引进度投影：原有字段只增不改，新增持久化健康、文件级计数与停止操作结果。 */
public record IndexStatusResponse(
        String jobId,
        String runId,
        IndexStatus status,
        IndexPhase phase,
        String mode,
        long startedAt,
        long finishedAt,
        long elapsedMs,
        int total,
        int processed,
        int runProcessed,
        int skipped,
        int failed,
        int batchIndex,
        int batchCount,
        List<String> currentFiles,
        int promptTokens,
        int completionTokens,
        int mapVersion,
        boolean mapComplete,
        boolean stopRequested,
        StopReason stopReason,
        int totalFiles,
        int processedFiles,
        int failedFiles,
        int currentFileOverflow,
        boolean fileProgressAvailable,
        long snapshotRevision,
        long snapshotSavedAt,
        SnapshotStatus snapshotStatus,
        String lastError,
        boolean stopAccepted,
        ControlResult controlResult
) {
}