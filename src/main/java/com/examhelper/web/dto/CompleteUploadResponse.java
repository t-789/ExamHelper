package com.examhelper.web.dto;

import com.examhelper.model.DomainEnums.UploadSessionStatus;

/** 合并并创建唯一导入任务的结果。 */
public record CompleteUploadResponse(
        String uploadId,
        UploadSessionStatus status,
        String importJobId,
        String archiveSha256,
        boolean duplicate
) {
}