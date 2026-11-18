package com.examhelper.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 兼容旧配置/手工装配入口；索引任务不再使用此预算拦截，仅检查用户与服务器日额度。
 */
@ConfigurationProperties(prefix = "examhelper.index")
public record IndexBudgetProperties(
        int taskTokenBudget
) {
}
