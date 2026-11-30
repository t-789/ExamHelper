package com.examhelper.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.util.unit.DataSize;

/** 配置契约：未设环境变量时取默认值；索引预算与生成预算互不引用。 */
class ConfigContractTest {

    @Test
    void defaultsComeFromApplicationYml() throws Exception {
        MockEnvironment env = yamlEnvironment();

        assertNull(env.getProperty("examhelper.index.task-token-budget", Integer.class));
        assertEquals(3, env.getProperty("examhelper.index.concurrency", Integer.class));
        assertNull(env.getProperty("examhelper.quota.task-token-budget", Integer.class));
        assertNull(env.getProperty("examhelper.index.max-output-tokens", Integer.class));
        assertNull(env.getProperty("examhelper.write.max-output-tokens", Integer.class));
        assertNull(env.getProperty("examhelper.plan.max-chapters", Integer.class));
        assertEquals(2000000,
                env.getProperty("examhelper.quota.server-daily-token-limit", Long.class));
        assertEquals(10000, env.getProperty("examhelper.plan.default-budget", Integer.class));
        assertEquals(24,
                env.getProperty("examhelper.retrieve.max-chunks-per-chapter", Integer.class));
        assertEquals(Boolean.FALSE,
                env.getProperty("examhelper.invite.required", Boolean.class));
        assertEquals(4, env.getProperty("examhelper.index.batch-concurrency", Integer.class));
        assertEquals(Boolean.TRUE,
                env.getProperty("examhelper.review.llm-enabled", Boolean.class));
        assertEquals("auto", env.getProperty("examhelper.llm.thinking", String.class));
        assertEquals("low", env.getProperty("examhelper.llm.reasoning-effort", String.class));
        assertEquals(4, env.getProperty("examhelper.write.chapter-concurrency", Integer.class));
        assertEquals(1500L, env.getProperty("examhelper.write.cache-warmup-ms", Long.class));
        assertEquals(Boolean.TRUE, env.getProperty("examhelper.review.async", Boolean.class));
        assertEquals(24000, env.getProperty("examhelper.review.max-html-chars", Integer.class));
        assertEquals("disabled", env.getProperty("examhelper.review.thinking", String.class));

        assertEquals(DataSize.ofMegabytes(8),
                env.getProperty("examhelper.upload.chunk-size", DataSize.class));
        assertEquals(24, env.getProperty("examhelper.upload.session-ttl-hours", Integer.class));
        assertEquals(60,
                env.getProperty("examhelper.upload.cleanup-interval-minutes", Integer.class));
    }

    @Test
    void legacyTaskBudgetKeysAreAbsent() throws Exception {
        MockEnvironment env = yamlEnvironment();
        env.setProperty("EXAMHELPER_INDEX_TASK_TOKEN_BUDGET", "777");
        env.setProperty("EXAMHELPER_TASK_TOKEN_BUDGET", "555");
        env.setProperty("EXAMHELPER_INDEX_MAX_OUTPUT", "64");
        env.setProperty("EXAMHELPER_WRITE_MAX_OUTPUT", "64");

        assertNull(env.getProperty("examhelper.index.task-token-budget", Integer.class));
        assertNull(env.getProperty("examhelper.quota.task-token-budget", Integer.class));
        assertNull(env.getProperty("examhelper.index.max-output-tokens", Integer.class));
        assertNull(env.getProperty("examhelper.write.max-output-tokens", Integer.class));
    }

    @Test
    void uploadChunkSizeOverridesConfig() throws Exception {
        MockEnvironment env = yamlEnvironment();
        env.setProperty("EXAMHELPER_UPLOAD_CHUNK_SIZE", "16MB");

        assertEquals(DataSize.ofMegabytes(16),
                env.getProperty("examhelper.upload.chunk-size", DataSize.class));
    }

    private static MockEnvironment yamlEnvironment() throws Exception {
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        List<PropertySource<?>> sources = loader.load("application.yml",
                new ClassPathResource("application.yml"));
        MockEnvironment env = new MockEnvironment();
        sources.forEach(env.getPropertySources()::addLast);
        env.setConversionService(new ApplicationConversionService());
        return env;
    }
}
