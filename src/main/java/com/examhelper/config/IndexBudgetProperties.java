package com.examhelper.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 索引逻辑任务预算，与生成侧 examhelper.quota.task-token-budget 完全独立。
 * 独立绑定同一前缀，避免给 ExamHelperProperties.Index 增加构造参数破坏既有调用方。
 */
@ConfigurationProperties(prefix = "examhelper.index")
public record IndexBudgetProperties(
        @DefaultValue("120000") int taskTokenBudget
) {
}