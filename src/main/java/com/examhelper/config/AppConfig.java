package com.examhelper.config;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.unit.DataSize;

@Configuration
@EnableConfigurationProperties({ExamHelperProperties.class, IndexBudgetProperties.class,
        UploadProperties.class})
public class AppConfig {

    private static final Logger log = LoggerFactory.getLogger(AppConfig.class);

    /** 多课程索引默认并行度；非法配置回退到该值。 */
    public static final int DEFAULT_INDEX_CONCURRENCY = 3;
    /** 并行度上限：超过视为配置错误并回退，避免线程数与 SQLite 写竞争失控。 */
    public static final int MAX_INDEX_CONCURRENCY = 64;

    private static final long MIN_CHUNK_BYTES = DataSize.ofMegabytes(1).toBytes();
    private static final long MAX_CHUNK_BYTES = DataSize.ofMegabytes(16).toBytes();

    /** 配置并行度：<=0 或超过上限时回退默认值并告警，不因单个非法值拒绝启动。 */
    public static int resolveIndexConcurrency(ExamHelperProperties props) {
        int configured = props.index() == null
                ? DEFAULT_INDEX_CONCURRENCY : props.index().concurrency();
        if (configured <= 0 || configured > MAX_INDEX_CONCURRENCY) {
            log.warn("examhelper.index.concurrency={} 非法，已回退默认并行度 {}",
                    configured, DEFAULT_INDEX_CONCURRENCY);
            return DEFAULT_INDEX_CONCURRENCY;
        }
        return configured;
    }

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

    /**
     * 多课程有界索引执行器：并行度取 examhelper.index.concurrency（默认 3）。
     * SynchronousQueue + 预启动核心线程 = 无等待队列；满载时由调用方快速失败并返回 429，
     * 不把请求排进队列，也不改变“同一课程只有一个执行体”的约束。
     */
    @Bean(name = "indexExecutor", destroyMethod = "shutdown")
    public ExecutorService indexExecutor(ExamHelperProperties props) {
        int concurrency = resolveIndexConcurrency(props);
        ThreadPoolExecutor executor = new ThreadPoolExecutor(concurrency, concurrency,
                0L, TimeUnit.MILLISECONDS, new SynchronousQueue<>(), r -> {
                    Thread t = new Thread(r, "examhelper-index");
                    t.setDaemon(true);
                    return t;
                }, new ThreadPoolExecutor.AbortPolicy());
        executor.prestartAllCoreThreads();
        log.info("index executor ready concurrency={} queue=0", concurrency);
        return executor;
    }

    /** 启动即校验分片与会话配置，避免非法值在首批上传时才暴露。 */
    @Bean
    public UploadSettings uploadSettings(UploadProperties upload) {
        long bytes = upload.chunkSize() == null ? 0 : upload.chunkSize().toBytes();
        if (bytes < MIN_CHUNK_BYTES || bytes > MAX_CHUNK_BYTES) {
            throw new IllegalStateException(
                    "examhelper.upload.chunk-size 必须在 1～16 MiB 之间，当前=" + bytes + " bytes");
        }
        if (upload.sessionTtlHours() <= 0) {
            throw new IllegalStateException("examhelper.upload.session-ttl-hours 必须大于 0");
        }
        if (upload.cleanupIntervalMinutes() <= 0) {
            throw new IllegalStateException(
                    "examhelper.upload.cleanup-interval-minutes 必须大于 0");
        }
        return new UploadSettings(upload.chunkSize(), upload.sessionTtlHours(),
                upload.cleanupIntervalMinutes());
    }

    public record UploadSettings(DataSize chunkSize, int sessionTtlHours,
                                 int cleanupIntervalMinutes) {
    }
}