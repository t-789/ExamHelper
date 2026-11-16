package com.examhelper.web.dto;

/** 单片确认结果；sha256 始终以服务端计算值为准。 */
public record ChunkAckResponse(
        String uploadId,
        int chunkIndex,
        long size,
        String sha256,
        int receivedChunks,
        int totalChunks,
        boolean duplicate
) {
}