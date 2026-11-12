package com.examhelper.billing;

import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.TaskRow;
import com.examhelper.model.Models.TokenGroup;
import com.examhelper.model.Models.TokenTotal;
import com.examhelper.store.Db;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** 用量聚合：任务/课程两套看板数据，按 agent 与 chapter 双向合计自洽。 */
@Component
public class TokenMeter {

    private final Db db;
    private final QuotaService quotaService;

    public TokenMeter(Db db, QuotaService quotaService) {
        this.db = db;
        this.quotaService = quotaService;
    }

    public String normalizeBasis(String basis) {
        String value = basis == null ? "CLEAN" : basis.strip().toUpperCase(java.util.Locale.ROOT);
        if (!value.equals("CLEAN") && !value.equals("RAW")) {
            throw new IllegalArgumentException("INVALID_BASIS");
        }
        return value;
    }

    public Map<String, Object> taskTokens(String taskId, String basis) {
        TaskRow task = db.getTask(taskId);
        if (task == null) {
            throw new IllegalArgumentException("任务不存在");
        }
        String normalized = normalizeBasis(basis);
        int baseline = "RAW".equals(normalized)
                ? db.rawBaselineTokens(task.courseId()) : db.baselineTokens(task.courseId());
        TokenTotal total = db.totalTokens(taskId);
        List<TokenGroup> byAgent = db.tokenGroups(taskId, "agent");
        List<TokenGroup> byChapter = db.tokenGroups(taskId, "chapter");
        String userId = db.getCourseOwner(task.courseId());
        long remaining = quotaService.snapshot(userId).remaining();
        return payload(total, baseline, normalized, byAgent, byChapter, userId, remaining);
    }

    public Map<String, Object> dashboard(String courseId, String basis) {
        if (db.getCourse(courseId) == null) {
            throw new IllegalArgumentException("课程不存在");
        }
        String normalized = normalizeBasis(basis);
        int baseline = "RAW".equals(normalized)
                ? db.rawBaselineTokens(courseId) : db.baselineTokens(courseId);
        int taskTokens = 0;
        int taskCalls = 0;
        for (TaskRow task : db.listTasks(courseId)) {
            TokenTotal t = db.totalTokens(task.id());
            taskTokens += t.total();
            taskCalls += t.calls();
        }
        TokenTotal index = db.totalTokens("course:" + courseId);
        int actual = taskTokens + index.total();
        List<DocumentRow> docs = db.listDocuments(courseId);
        List<ChunkRow> chunks = db.listChunks(courseId);
        Map<String, Integer> roles = new LinkedHashMap<>();
        docs.forEach(d -> roles.merge(d.role() == null ? "OTHER" : d.role(), 1, Integer::sum));

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("courseId", courseId);
        resp.put("basis", normalized);
        resp.put("documents", docs.size());
        resp.put("chunks", chunks.size());
        resp.put("roles", roles);
        resp.put("tasks", db.listTasks(courseId).size());
        resp.put("taskCalls", taskCalls);
        resp.put("indexTokens", index.total());
        resp.put("taskTokens", taskTokens);
        resp.put("actualTokens", actual);
        resp.put("baselineTokens", baseline);
        resp.put("savingRate", TokenMath.savingRate(baseline, actual));
        resp.put("cacheRate", TokenMath.cacheRate(index.promptTokens(), index.cacheHitTokens()));
        return resp;
    }

    private Map<String, Object> payload(TokenTotal total, int baseline, String basis,
                                        List<TokenGroup> byAgent, List<TokenGroup> byChapter,
                                        String userId, long remaining) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("basis", basis);
        resp.put("promptTokens", total.promptTokens());
        resp.put("cacheHitTokens", total.cacheHitTokens());
        resp.put("completionTokens", total.completionTokens());
        resp.put("calls", total.calls());
        resp.put("actualTokens", total.total());
        resp.put("baselineTokens", baseline);
        resp.put("cacheRate", TokenMath.cacheRate(total.promptTokens(), total.cacheHitTokens()));
        resp.put("savingRate", TokenMath.savingRate(baseline, total.total()));
        resp.put("byAgent", byAgent);
        resp.put("byChapter", byChapter);
        resp.put("userId", userId);
        resp.put("remaining", remaining);
        return resp;
    }
}