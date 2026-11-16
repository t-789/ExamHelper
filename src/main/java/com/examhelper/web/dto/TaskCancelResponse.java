package com.examhelper.web.dto;

import com.examhelper.model.DomainEnums.ControlResult;
import com.examhelper.model.DomainEnums.StopReason;

/**
 * 生成任务停止响应：原 taskId 保留，新增幂等操作结果与最新真实状态。
 * cancelAccepted 只表示本次请求是否写入首个候选；重复请求返回 false 与同一状态。
 */
public record TaskCancelResponse(
        String taskId,
        boolean cancelAccepted,
        ControlResult controlResult,
        String status,
        StopReason stopReason,
        String error,
        String message
) {
}