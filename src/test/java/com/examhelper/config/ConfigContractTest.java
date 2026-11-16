package com.examhelper.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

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

        assertEquals(120000, env.getProperty("examhelper.index.task-token-budget", Integer.class));
        assertEquals(3, env.getProperty("examhelper.index.concurrency", Integer.class));
        assertEquals(120000, env.getProperty("examhelper.quota.task-token-budget", Integer.class));

        assertEquals(DataSize.ofMegabytes(8),
                env.getProperty("examhelper.upload.chunk-size", DataSize.class));
        assertEquals(24, env.getProperty("examhelper.upload.session-ttl-hours", Integer.class));
        assertEquals(60,
                env.getProperty("examhelper.upload.cleanup-interval-minutes", Integer.class));
    }

    @Test
    void indexAndGenerationBudgetsAreIndependent() throws Exception {
        MockEnvironment env = yamlEnvironment();
        env.setProperty("EXAMHELPER_INDEX_TASK_TOKEN_BUDGET", "777");

        assertEquals(777, env.getProperty("examhelper.index.task-token-budget", Integer.class),
                "索引预算应读取自己的环境变量");
        assertEquals(120000, env.getProperty("examhelper.quota.task-token-budget", Integer.class),
                "修改索引预算不得影响生成预算");

        env.setProperty("EXAMHELPER_TASK_TOKEN_BUDGET", "555");
        assertEquals(555, env.getProperty("examhelper.quota.task-token-budget", Integer.class),
                "生成预算读取自己的环境变量");
        assertEquals(777, env.getProperty("examhelper.index.task-token-budget", Integer.class),
                "修改生成预算不得影响索引预算");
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