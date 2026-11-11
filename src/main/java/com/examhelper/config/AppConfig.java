package com.examhelper.config;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(ExamHelperProperties.class)
public class AppConfig {

    /** 解析任务独立线程：大文件解析不应阻塞生成任务 */
    @Bean(name = "ingestExecutor", destroyMethod = "shutdown")
    public ExecutorService ingestExecutor() {
        return Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "examhelper-ingest");
            t.setDaemon(true);
            return t;
        });
    }

    /** 生成任务单线程：避免并发大 prompt 与 SQLite 写竞争 */
    @Bean(name = "generateExecutor", destroyMethod = "shutdown")
    public ExecutorService generateExecutor() {
        return Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "examhelper-generate");
            t.setDaemon(true);
            return t;
        });
    }

    /** 索引任务与导入/生成分离，避免大课程建索引时互相阻塞 */
    @Bean(name = "indexExecutor", destroyMethod = "shutdown")
    public ExecutorService indexExecutor() {
        return Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "examhelper-index");
            t.setDaemon(true);
            return t;
        });
    }
}