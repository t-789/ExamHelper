package com.examhelper.web.dto;

import java.util.UUID;

/** 创建同一 zip 上传会话；clientToken 用于幂等重试。 */
public record CreateUploadSessionRequest(
        String fileName,
        long fileSize,
        long lastModified,
        int chunkSize,
        int totalChunks,
        UUID clientToken
) {
}