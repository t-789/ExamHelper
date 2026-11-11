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
            int tokensUsed
    ) {
    }

    public record TraceRow(
            String taskId,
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

    public record TokenTotal(int promptTokens, int cacheHitTokens, int completionTokens, int calls) {
        public int total() {
            return promptTokens + completionTokens;
        }
    }

    public record TokenGroup(String key, int promptTokens, int cacheHitTokens,
                             int completionTokens, int calls, long latencyMs) {
        public int total() {
            return promptTokens + completionTokens;
        }
    }
}