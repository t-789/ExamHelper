package com.examhelper.index;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * 进程内索引执行体登记簿：courseId → 当前 runId。
 * 只用于判断本进程是否存在活动执行体，持久化状态仍以 index_job/index_run 为事实源。
 */
@Component
public class IndexExecutionRegistry {

    private final Map<String, String> activeRuns = new ConcurrentHashMap<>();

    public void register(String courseId, String runId) {
        activeRuns.put(courseId, runId);
    }

    public void release(String courseId, String runId) {
        if (runId == null) {
            activeRuns.remove(courseId);
            return;
        }
        activeRuns.remove(courseId, runId);
    }

    public boolean isRunning(String courseId) {
        return activeRuns.containsKey(courseId);
    }

    public String runIdOf(String courseId) {
        return activeRuns.get(courseId);
    }

    public int activeCount() {
        return activeRuns.size();
    }
}