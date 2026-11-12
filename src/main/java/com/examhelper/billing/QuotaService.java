package com.examhelper.billing;

import com.examhelper.config.ExamHelperProperties;
import com.examhelper.model.Models.UserRow;
import com.examhelper.store.Db;
import com.examhelper.web.ApiException;
import java.time.LocalDate;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * 额度唯一计算口径：
 * base = dailyBudgetTokens > 0 ? dailyBudgetTokens : quota.dailyTokenLimit；
 * effective = base；remaining = effective - (used + estimated)。
 * 历史 bonus_tokens 列保留兼容，但不参与有效额度或剩余额度计算。
 * auth 或 quota 任一关闭时只计量不拦截。
 */
@Service
public class QuotaService {

    public record Snapshot(long dailyBudgetTokens, long globalDailyLimit, long bonusTokens,
                           long effectiveDailyLimit, long usedToday, long actualTokens,
                           long estimatedTokens, long remaining) {
    }

    private final Db db;
    private final ExamHelperProperties props;

    public QuotaService(Db db, ExamHelperProperties props) {
        this.db = db;
        this.props = props;
    }

    public boolean enabled() {
        return props.auth() != null && props.auth().enabled()
                && props.quota() != null && props.quota().enabled();
    }

    public long minRequired() {
        return Math.max(1, props.quota().minRequiredTokens());
    }

    public Snapshot snapshot(String userId) {
        long global = props.quota().dailyTokenLimit();
        if (userId == null) {
            return new Snapshot(0, global, 0, global, 0, 0, 0, global);
        }
        UserRow user = db.getUserById(userId);
        if (user == null) {
            return new Snapshot(0, global, 0, global, 0, 0, 0, global);
        }
        long base = user.dailyBudgetTokens() > 0 ? user.dailyBudgetTokens() : global;
        long effective = base;
        String date = LocalDate.now().toString();
        long used = db.usedTokensOn(userId, date);
        long actual = db.actualTokensOn(userId, date);
        long estimated = db.estimatedTokensOn(userId, date);
        return new Snapshot(user.dailyBudgetTokens(), global, user.bonusTokens(), effective,
                used, actual, estimated, Math.max(0, effective - used));
    }

    /** 入口校验：额度不足抛 429，调用方据此拒绝创建任务或索引。 */
    public void require(String userId, long required) {
        if (!enabled() || userId == null) {
            return;
        }
        Snapshot snapshot = snapshot(userId);
        if (snapshot.remaining() < required) {
            throw new ApiException(429, "QUOTA_EXCEEDED", "今日额度不足",
                    Map.of("remaining", snapshot.remaining(), "required", required));
        }
    }

    public void requireMin(String userId) {
        require(userId, minRequired());
    }

    public boolean taskBudgetExceeded(String taskId) {
        if (!enabled()) {
            return false;
        }
        int budget = props.quota().taskTokenBudget();
        return budget > 0 && db.totalTokens(taskId).total() >= budget;
    }
}