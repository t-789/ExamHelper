package com.examhelper.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "examhelper")
public record ExamHelperProperties(
        String dataDir,
        String importRoots,
        Llm llm,
        Index index,
        Plan plan,
        Retrieve retrieve,
        Write write,
        Review review,
        Quota quota,
        Baseline baseline
) {
    public record Llm(
            String baseUrl,
            String apiKey,
            String modelFlash,
            String modelPro,
            int timeoutSeconds,
            String mock,
            int maxRetries
    ) {
    }

    public record Index(int batchSize, int concurrency, String llmEnabled, int maxOutputTokens) {
    }

    public record Plan(int defaultBudget, String defaultDepth, int maxChapters) {
    }

    public record Retrieve(int maxChunksPerChapter) {
    }

    public record Write(int maxOutputTokens, int maxInputChars) {
    }

    public record Review(boolean llmEnabled, int maxRewrite, int contextChars) {
    }

    public record Quota(boolean enabled, int taskTokenBudget, int dailyTokenLimit) {
    }

    public record Baseline(double cleanCoef, double rawCoef) {
    }
}