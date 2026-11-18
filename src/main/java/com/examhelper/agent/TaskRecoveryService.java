package com.examhelper.agent;

import com.examhelper.model.Models.TaskRow;
import com.examhelper.store.Db;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 启动恢复：生成任务只提交到进程内执行器，重启后不会有执行体接管。
 * 本服务把残留的 PENDING/RUNNING 任务标记为明确中断终态，并保留已完成章节的可读产物；
 * 不自动续跑，也不伪造成功。
 */
@Service
public class TaskRecoveryService {

    private static final Logger log = LoggerFactory.getLogger(TaskRecoveryService.class);

    private final Db db;
    private final GenerateService generate;

    public TaskRecoveryService(Db db, GenerateService generate) {
        this.db = db;
        this.generate = generate;
    }

    public void recover() {
        List<TaskRow> tasks = db.resumableGenerationTasks();
        long now = System.currentTimeMillis();
        for (TaskRow task : tasks) {
            try {
                generate.flushGuide(task.id());
            } catch (Exception e) {
                log.warn("生成任务恢复时组装已完成章节失败 task={}: {}", task.id(), e.toString());
            }
            int sections = db.listSections(task.id()).size();
            int tokens = db.totalTokens(task.id()).total();
            db.markTaskInterrupted(task.id(), tokens, now);
            db.insertTaskEvent(task.id(), "RECOVERY", "WARN", "TASK_INTERRUPTED", 0);
            log.warn("generation task interrupted task={} previousStatus={} sections={} tokens={}",
                    task.id(), task.status(), sections, tokens);
        }
        if (!tasks.isEmpty()) {
            log.info("generation recovery finished candidates={} interrupted={}",
                    tasks.size(), tasks.size());
        }
    }
}