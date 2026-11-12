package com.examhelper.model;

/** 领域对象（直接映射 SQLite 行，字段与前端 JSON 一致） */
public final class Models {

    private Models() {
    }

    public record Course(String id, String name, String type, long createdAt) {
    }

    public record DocumentRow(
            String id,
            String courseId,
            String relPath,
            String ext,
            String role,
            int pages,
            int rawChars,
            int cleanChars,
            int lowTextPages,
            String skipReason,
            String status,
            int estTokens,
            int headerFooterLines,
            int duplicatePages
    ) {
    }

    public record ChunkRow(
            String id,
            String documentId,
            String courseId,
            int seq,
            int locStart,
            int locEnd,
            String locKind,
            String headingPath,
            String text,
            int estTokens,
            String summary,
            String priority
    ) {
    }

    public record TaskRow(
            String id,
            String courseId,
            String request,
            String status,
            String error,
            long baselineTokens,
            String outputPath,
            long createdAt,
            long finishedAt,
            String inviteCode,
            String depth,
            boolean needPractice,
            String scopeJson,
            int tokensUsed,
            String stopReason
    ) {
    }

    public record TraceRow(
            String taskId,
            String userId,
            String agent,
            String model,
            int promptTokens,
            int cacheHitTokens,
            int completionTokens,
            long latencyMs,
            String chapter,
            boolean success,
            String errorCode,
            String requestId
    ) {
    }

    public record SectionRow(
            String id,
            String taskId,
            int idx,
            String chapter,
            String html,
            String memory,
            int inputTokens,
            int outputTokens
    ) {
    }

    public record ImportJobRow(
            String id,
            String courseId,
            String phase,
            String status,
            int total,
            int done,
            int failed,
            long startedAt,
            long finishedAt,
            String error
    ) {
    }

    public record KnowledgeMapRow(
            String courseId,
            int version,
            String treeJson,
            String source,
            int chunkCount,
            int estTokens,
            long createdAt
    ) {
    }

    public record TaskEventRow(
            long id,
            String taskId,
            String phase,
            String status,
            String message,
            long latencyMs,
            long createdAt
    ) {
    }

    /** 质检结论。source 区分 RULE / LLM；resolved 表示重写后该项是否已消失。 */
    public record ReviewFindingRow(
            String id,
            String taskId,
            String chapter,
            String rule,
            String severity,
            String slot,
            String message,
            String source,
            boolean resolved,
            long createdAt
    ) {
    }

    public record TokenTotal(int promptTokens, int cacheHitTokens, int completionTokens, int calls) {
        public int total() {
            return promptTokens + completionTokens;
        }
    }

    /** 用户。password_hash 不得出现在任何 API 响应中。 */
    public record UserRow(
            String id,
            String username,
            String displayName,
            String passwordHash,
            String role,
            String status,
            long dailyBudgetTokens,
            long bonusTokens,
            String inviteCode,
            long createdAt,
            Long lastLoginAt,
            String lastLoginIpHash,
            int failedLoginCount,
            Long lockedUntil
    ) {
    }

    /** 服务端会话。id_hash 是 Cookie 原始随机值的 SHA-256，库中不存原文。 */
    public record SessionRow(
            String idHash,
            String userId,
            long createdAt,
            long lastSeenAt,
            long expiresAt,
            boolean revoked
    ) {
    }

    /** 邀请码。status: UNUSED / USED / DISABLED / EXPIRED。 */
    public record InviteRow(
            String code,
            long bonusTokens,
            String status,
            Long expiresAt,
            String createdBy,
            String usedBy,
            Long usedAt,
            String batchId,
            long createdAt
    ) {
    }

    /** 管理员操作审计。detail_json 不得包含密码或完整邀请码。 */
    public record AuditRow(
            String id,
            String adminUserId,
            String action,
            String targetType,
            String targetId,
            String detailJson,
            String ipHash,
            long createdAt
    ) {
    }

    public record TokenGroup(String key, int promptTokens, int cacheHitTokens,
                             int completionTokens, int calls, long latencyMs) {
        public int total() {
            return promptTokens + completionTokens;
        }
    }
}