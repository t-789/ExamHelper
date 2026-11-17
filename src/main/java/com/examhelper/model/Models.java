package com.examhelper.model;

import com.examhelper.model.DomainEnums.AnswerOrigin;
import com.examhelper.model.DomainEnums.BankCategory;
import com.examhelper.model.DomainEnums.ConsistencyStatus;
import com.examhelper.model.DomainEnums.PracticeMatchType;
import com.examhelper.model.DomainEnums.PracticeMode;
import com.examhelper.model.DomainEnums.PracticeProcessing;
import com.examhelper.model.DomainEnums.PracticeSourceKind;
import com.examhelper.model.DomainEnums.QuestionUnitStatus;
import java.util.List;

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
            String stopReason,
            String errorCode
    ) {
        public TaskRow(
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
            this(id, courseId, request, status, error, baselineTokens, outputPath, createdAt,
                    finishedAt, inviteCode, depth, needPractice, scopeJson, tokensUsed, stopReason,
                    null);
        }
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

    /** v5 逻辑索引任务与最新快照。 */
    public record IndexJobRow(
            String jobId,
            String courseId,
            String ownerId,
            boolean current,
            String currentRunId,
            String status,
            String phase,
            int totalChunks,
            int processedChunks,
            int totalFiles,
            int processedFiles,
            int failedFiles,
            String currentFilesJson,
            int currentFileOverflow,
            int batchIndex,
            int batchCount,
            int mapVersion,
            boolean mapComplete,
            String mode,
            int tokenBudget,
            int tokensUsed,
            String stopReason,
            String lastError,
            long snapshotRevision,
            Long snapshotSavedAt,
            long createdAt,
            long updatedAt,
            Long finishedAt
    ) {
    }

    /** v5 每次索引执行/续跑历史。 */
    public record IndexRunRow(
            String runId,
            String jobId,
            int runSeq,
            String resumedFromRunId,
            String status,
            String phase,
            int startProcessed,
            int runProcessed,
            int failedBatches,
            int promptTokens,
            int completionTokens,
            long startedAt,
            Long finishedAt,
            boolean stopRequested,
            String pendingStopReason,
            Long pendingStopAt,
            String stopReason,
            String lastError
    ) {
    }

    /** v5 同一 zip 分片上传会话。 */
    public record UploadSessionRow(
            String uploadId,
            String courseId,
            String ownerId,
            String clientToken,
            String fileName,
            long fileSize,
            Long lastModified,
            int chunkSize,
            int totalChunks,
            int receivedChunks,
            String status,
            String archiveSha256,
            String importJobId,
            String error,
            long createdAt,
            long updatedAt,
            long expiresAt,
            Long completedAt
    ) {
    }

    /** v5 已确认分片。storageKey 为服务端相对键，不对外。 */
    public record UploadChunkRow(
            String uploadId,
            int chunkIndex,
            long size,
            String sha256,
            String storageKey,
            long confirmedAt
    ) {
    }

    /** v5 单文件重试。requestKey 用于同一请求幂等。 */
    public record DocumentRetryRow(
            String retryId,
            String documentId,
            String requestKey,
            String status,
            String error,
            long createdAt,
            Long startedAt,
            Long finishedAt
    ) {
    }

    public record PracticeRequirement(
            PracticeMode mode,
            Long target,
            long minimum,
            Long userMaximum
    ) {
        public PracticeRequirement {
            if (mode == null || minimum < 0 || (target != null && target < 0)
                    || (userMaximum != null && userMaximum < 0)) {
                throw new IllegalArgumentException("INVALID_PRACTICE_COUNT");
            }
            switch (mode) {
                case NONE -> {
                    if (target != null || minimum != 0 || userMaximum != null) {
                        throw new IllegalArgumentException("INVALID_PRACTICE_COUNT");
                    }
                }
                case EXACT -> {
                    if (target == null || minimum != target || userMaximum != null) {
                        throw new IllegalArgumentException("INVALID_PRACTICE_COUNT");
                    }
                }
                case AT_LEAST -> {
                    if (target != null || userMaximum != null) {
                        throw new IllegalArgumentException("INVALID_PRACTICE_COUNT");
                    }
                }
                case AT_MOST -> {
                    if (target != null || minimum != 0 || userMaximum == null) {
                        throw new IllegalArgumentException("INVALID_PRACTICE_COUNT");
                    }
                }
            }
        }

        public static PracticeRequirement none() {
            return new PracticeRequirement(PracticeMode.NONE, null, 0, null);
        }

        public static PracticeRequirement exact(long count) {
            return new PracticeRequirement(PracticeMode.EXACT, count, count, null);
        }

        public static PracticeRequirement atLeast(long count) {
            return new PracticeRequirement(PracticeMode.AT_LEAST, null, count, null);
        }

        public static PracticeRequirement atMost(long count) {
            return new PracticeRequirement(PracticeMode.AT_MOST, null, 0, count);
        }
    }

    public record PracticeAllocation(Long total, Long perChapter, PracticeMode mode) {
        public PracticeAllocation {
            if (mode == null || (total != null && total < 0) || (perChapter != null && perChapter < 0)
                    || (mode == PracticeMode.NONE && (total != null || perChapter != null))
                    || (mode != PracticeMode.NONE && total == null && perChapter == null)) {
                throw new IllegalArgumentException("INVALID_PRACTICE_COUNT");
            }
        }
    }

    public record ChapterPracticePlan(
            String chapterKey,
            String chapterName,
            Integer chapterNumber,
            PracticeRequirement requirement,
            boolean allowsBankLookup
    ) {
        public ChapterPracticePlan {
            if (chapterKey == null || chapterKey.isBlank() || chapterName == null
                    || requirement == null) {
                throw new IllegalArgumentException("INVALID_CHAPTER_PRACTICE_PLAN");
            }
        }
    }

    public record PracticeCitation(String slot, String questionUnitId, String familyId) {
        public PracticeCitation {
            if (slot == null || !slot.matches("P[1-9][0-9]*")
                    || questionUnitId == null || questionUnitId.isBlank()
                    || familyId == null || familyId.isBlank()) {
                throw new IllegalArgumentException("INVALID_PRACTICE_CITATION");
            }
        }
    }

    public record CandidateEvidence(
            String familyId,
            PracticeMatchType matchType,
            List<String> matchedTerms,
            boolean usedInTask
    ) {
        public CandidateEvidence {
            matchedTerms = matchedTerms == null ? List.of() : List.copyOf(matchedTerms);
        }
    }

    public record WriterPractice(
            String stem,
            String answer,
            String analysis,
            PracticeSourceKind sourceKind,
            BankCategory bankCategory,
            PracticeProcessing processing,
            AnswerOrigin answerOrigin,
            List<String> pSlots,
            List<String> sSlots,
            String identityText
    ) {
        public WriterPractice {
            if (stem == null || stem.isBlank() || answer == null || answer.isBlank()
                    || analysis == null || analysis.isBlank() || sourceKind == null
                    || answerOrigin == null) {
                throw new IllegalArgumentException("INVALID_WRITER_PRACTICE");
            }
            pSlots = pSlots == null ? List.of() : List.copyOf(pSlots);
            sSlots = sSlots == null ? List.of() : List.copyOf(sSlots);

        }
    }

    public record QuestionLocation(
            String chunkId,
            int partOrdinal,
            Integer charStart,
            Integer charEnd,
            String locKind,
            int locStart,
            int locEnd
    ) {
    }

    public record QuestionUnit(
            String unitId,
            String familyId,
            String courseId,
            String documentId,
            BankCategory sourceRole,
            int ordinal,
            String stem,
            String fullText,
            String answerText,
            String analysisText,
            List<Integer> declaredChapterNumbers,
            long sourceRevision,
            QuestionUnitStatus status,
            List<QuestionLocation> locations
    ) {
        public QuestionUnit {
            declaredChapterNumbers = declaredChapterNumbers == null ? List.of()
                    : List.copyOf(declaredChapterNumbers);
            locations = locations == null ? List.of() : List.copyOf(locations);
        }
    }

    public record CourseIndexState(
            String courseId,
            long currentRevision,
            ConsistencyStatus consistencyStatus,
            long currentMapVersion,
            long currentBlueprintRevision,
            long updatedAt
    ) {
    }

    public record UserDailyQuota(long effectiveLimit, long used, long remaining, String usageDate) {
    }

    public record ServerDailyQuota(long dailyLimit, long used, long remaining, String usageDate) {
    }

    /** 文档内部来源信息：retrySourceKey 等存储键不得进入 API DTO。 */
    public record DocumentStorageInfo(String retrySourceKey, int retryCount, String importJobId) {
    }
}