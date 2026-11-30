package com.examhelper.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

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
        Baseline baseline,
        Auth auth,
        Invite invite
) {
    public record Llm(
            String baseUrl,
            String apiKey,
            String modelFlash,
            String modelPro,
            int timeoutSeconds,
            String mock,
            int maxRetries,
            String thinking,
            String reasoningEffort
    ) {
        @ConstructorBinding
        public Llm {
        }

        public Llm(String baseUrl, String apiKey, String modelFlash, String modelPro,
                   int timeoutSeconds, String mock, int maxRetries) {
            this(baseUrl, apiKey, modelFlash, modelPro, timeoutSeconds, mock, maxRetries,
                    "auto", "low");
        }
    }

    // maxOutputTokens/maxInputChars/maxChapters/taskTokenBudget 仅兼容旧装配参数，不再用于限额。
    public record Index(int batchSize, int concurrency, String llmEnabled, int maxOutputTokens,
                        int batchConcurrency) {
        @ConstructorBinding
        public Index {
        }

        public Index(int batchSize, int concurrency, String llmEnabled, int maxOutputTokens) {
            this(batchSize, concurrency, llmEnabled, maxOutputTokens, 1);
        }
    }

    public record Plan(int defaultBudget, String defaultDepth, int maxChapters) {
    }

    public record Retrieve(int maxChunksPerChapter) {
    }

    public record Write(int maxOutputTokens, int maxInputChars, int chapterConcurrency,
                        long cacheWarmupMs) {
        @ConstructorBinding
        public Write {
        }

        public Write(int maxOutputTokens, int maxInputChars) {
            this(maxOutputTokens, maxInputChars, 1, 0L);
        }

        public Write(int maxOutputTokens, int maxInputChars, int chapterConcurrency) {
            this(maxOutputTokens, maxInputChars, chapterConcurrency, 0L);
        }
    }

    public record Review(boolean llmEnabled, int maxRewrite, int contextChars,
                         String llmSevereRules, boolean async, int maxHtmlChars,
                         String thinking) {
        @ConstructorBinding
        public Review {
        }

        public Review(boolean llmEnabled, int maxRewrite, int contextChars,
                      String llmSevereRules) {
            this(llmEnabled, maxRewrite, contextChars, llmSevereRules,
                    false, 24000, "disabled");
        }
    }

    public record Quota(boolean enabled, int taskTokenBudget, int dailyTokenLimit,
                        int minRequiredTokens, long serverDailyTokenLimit) {

    }

    public record Baseline(double cleanCoef, double rawCoef) {
    }

    /**
     * 认证配置。enabled=false 时退化为匿名访问（仅本地冒烟／离线演示），
     * adminPassword 只从环境变量读取，绝不写入配置文件或数据库种子。
     */
    public record Auth(boolean enabled, int sessionTtlHours, int loginMaxFailures,
                       int loginLockMinutes, String adminUsername, String adminPassword,
                       int pbkdf2Iterations, boolean cookieSecure, boolean csrfEnabled) {
    }

    public record Invite(int length, long defaultBonusTokens, int maxGeneratePerRequest,
                         boolean required) {
    }
}
