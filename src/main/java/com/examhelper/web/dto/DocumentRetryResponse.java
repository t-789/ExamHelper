package com.examhelper.web.dto;

import com.examhelper.model.DomainEnums.DocumentRetryStatus;

/** 单文件重试受理/幂等返回：duplicate=true 表示同一 Idempotency-Key 的重复请求。 */
public record DocumentRetryResponse(
        String retryId,
        DocumentRetryStatus status,
        DocumentView document,
        boolean duplicate
) {
}