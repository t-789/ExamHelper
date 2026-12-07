package com.examhelper.billing;

import com.examhelper.model.DomainEnums.ControlResult;
import com.examhelper.model.DomainEnums.StopReason;
import com.examhelper.model.Models.IndexRunRow;
import com.examhelper.model.Models.TaskRow;
import com.examhelper.store.Db;
import org.springframework.stereotype.Service;

/**
 * 停止仲裁唯一入口：用户停止、日额度检查、预算检查都竞争同一个停止候选。
 * 候选只在目标仍 RUNNING 且尚无候选时条件写入；它不是最终 stop_reason，
 * 最终状态由工作线程在边界做单条条件更新时按候选一次性决定。
 */
@Service
public class StopReasonArbiter {

    private final Db db;

    public StopReasonArbiter(Db db) {
        this.db = db;
    }

    /** 索引 run 停止候选；重复请求返回既有候选，不新增事件、不改原原因与时间。 */
    public ControlResult requestIndexStop(String runId, StopReason reason) {
        if (runId == null || runId.isBlank() || reason == null) {
            return ControlResult.NOT_RUNNING;
        }
        boolean userStop = reason == StopReason.USER_STOPPED;
        int rows = db.requestIndexStopCandidate(runId, reason.name(), userStop,
                System.currentTimeMillis());
        if (rows > 0) {
            return ControlResult.ACCEPTED;
        }
        IndexRunRow run = db.getIndexRun(runId);
        if (run == null) {
            return ControlResult.NOT_RUNNING;
        }
        return switch (run.status()) {
            case "RUNNING" -> run.pendingStopReason() == null
                    ? ControlResult.NOT_RUNNING : ControlResult.ALREADY_REQUESTED;
            case "PARTIAL" -> ControlResult.ALREADY_PARTIAL;
            case "DONE" -> ControlResult.ALREADY_DONE;
            default -> ControlResult.NOT_RUNNING;
        };
    }

    /** 生成任务停止候选；排队中（PENDING）直接立即停止为 PARTIAL，运行中走边界候选。 */
    public ControlResult requestTaskStop(String taskId, StopReason reason) {
        if (taskId == null || taskId.isBlank() || reason == null) {
            return ControlResult.NOT_RUNNING;
        }
        boolean userStop = reason == StopReason.USER_STOPPED;
        long now = System.currentTimeMillis();
        if (db.cancelPendingTask(taskId, reason.name(), userStop, now)) {
            if (userStop) {
                db.insertTaskEvent(taskId, "CANCEL", "WARN", "USER_STOPPED", 0);
            }
            return ControlResult.ACCEPTED;
        }
        int rows = db.requestTaskStopCandidate(taskId, reason.name(), userStop, now);
        if (rows > 0) {
            return ControlResult.ACCEPTED;
        }
        TaskRow task = db.getTask(taskId);
        if (task == null) {
            return ControlResult.NOT_RUNNING;
        }
        return switch (task.status()) {
            case "RUNNING" -> db.pendingTaskStopReason(taskId) == null
                    ? ControlResult.NOT_RUNNING : ControlResult.ALREADY_REQUESTED;
            case "PARTIAL" -> ControlResult.ALREADY_PARTIAL;
            case "DONE" -> ControlResult.ALREADY_DONE;
            default -> ControlResult.NOT_RUNNING;
        };
    }
}