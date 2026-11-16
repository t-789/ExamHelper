package com.examhelper.web.dto;

import com.examhelper.model.DomainEnums.UploadSessionStatus;
import java.util.List;

/** 上传会话概要；详情额外携带已确认分片清单。 */
public record UploadSessionResponse(
        String uploadId,
        UploadSessionStatus status,
        String fileName,
        long fileSize,
        long lastModified,
        int chunkSize,
        int totalChunks,
        int receivedChunks,
        List<Integer> confirmedChunks,
        long expiresAt,
        String importJobId,
        String error
) {
}