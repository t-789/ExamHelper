package com.examhelper.model;

/** 索引、上传与重试领域枚举。持久层仍存文本，服务层负责枚举校验。 */
public final class DomainEnums {

    private DomainEnums() {
    }

    /** INTERRUPTED 非终态；IDLE 仅接口投影，不落库。 */
    public enum IndexStatus {
        IDLE, RUNNING, INTERRUPTED, PARTIAL, DONE, FAILED
    }

    /** INTERRUPTED 保留中断前 phase。 */
    public enum IndexPhase {
        IDLE, CHUNK_INDEX, KNOWLEDGE_MAP, EXAM_BLUEPRINT, STOPPED, DONE, FAILED
    }

    /** 仅最终 PARTIAL 暴露为 stopReason。 */
    public enum StopReason {
        USER_STOPPED, QUOTA_EXHAUSTED, BUDGET_EXHAUSTED
    }

    /** 快照健康，不是业务状态。 */
    public enum SnapshotStatus {
        SAVED, STALE, UNAVAILABLE
    }

    /** COMPLETED 不等于导入 DONE。 */
    public enum UploadSessionStatus {
        UPLOADING, MERGING, COMPLETED, FAILED, EXPIRED
    }

    /** 对应一次重试结果。 */
    public enum DocumentRetryStatus {
        RETRYING, OK, LOW_TEXT, ERROR
    }

    /** 停止操作结果，不进入任务状态枚举。 */
    public enum ControlResult {
        ACCEPTED, ALREADY_REQUESTED, ALREADY_PARTIAL, ALREADY_DONE, NOT_RUNNING
    }
}