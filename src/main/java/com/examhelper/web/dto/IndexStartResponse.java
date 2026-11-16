package com.examhelper.web.dto;

import com.examhelper.model.DomainEnums.IndexStatus;

/** 建立或继续索引的受理结果。 */
public record IndexStartResponse(
        String jobId,
        String runId,
        IndexStatus status,
        int totalChunks,
        int processedChunks,
        String mode
) {
}