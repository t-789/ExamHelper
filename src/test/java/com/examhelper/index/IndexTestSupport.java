package com.examhelper.index;

import com.examhelper.config.ExamHelperProperties;
import com.examhelper.llm.LlmClient;
import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.Course;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.IndexJobRow;
import com.examhelper.store.Db;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** 索引批次测试基座：真实 SQLite + 手工装配，不依赖网络桩。 */
final class IndexTestSupport {

    static final long TIMEOUT_MS = 10_000;

    private IndexTestSupport() {
    }

    static ExamHelperProperties props(Path dataDir, int batchSize) {
        return new ExamHelperProperties(
                dataDir.toString(), "",
                new ExamHelperProperties.Llm("http://127.0.0.1:1/v1", "", "flash", "pro",
                        5, "true", 1),
                new ExamHelperProperties.Index(batchSize, 3, "auto", 1024),
                new ExamHelperProperties.Plan(4000, "standard", 30),
                new ExamHelperProperties.Retrieve(8),
                new ExamHelperProperties.Write(1024, 12000),
                new ExamHelperProperties.Review(false, 0, 400, ""),
                new ExamHelperProperties.Quota(false, 120000, 200000, 1, 2000000),
                new ExamHelperProperties.Baseline(0.7, 0.7),
                new ExamHelperProperties.Auth(false, 168, 5, 15, "admin", "", 1200,
                        false, false),
                new ExamHelperProperties.Invite(8, 0, 10, false));
    }

    static Db openDb(Path dir, int batchSize) {
        Db db = new Db(props(dir, batchSize));
        db.init();
        return db;
    }

    static IndexService service(Db db, ExamHelperProperties props, ExecutorService executor,
                                ChunkIndexer indexer, IndexExecutionRegistry registry,
                                IndexSnapshotStore snapshots) {
        return new IndexService(indexer, new KnowledgeMapBuilder(db),
                new ExamBlueprintBuilder(db), new IndexProductValidator(db), db,
                new com.examhelper.billing.QuotaService(db, props),
                new com.examhelper.config.IndexBudgetProperties(120000), props,
                new com.examhelper.billing.StopReasonArbiter(db), registry, snapshots,
                executor);
    }

    static ExecutorService executor() {
        return Executors.newFixedThreadPool(4);
    }

    static void seedCourse(Db db, String courseId) {
        db.insertCourse(new Course(courseId, "测试课程-" + courseId, "HARD",
                System.currentTimeMillis()), null);
    }

    static void seedFile(Db db, String courseId, String documentId, String relPath, int chunks) {
        db.insertDocument(new DocumentRow(documentId, courseId, relPath, "pptx", "LECTURE",
                1, 100, 100, 0, null, "OK", 100, 0, 0), "sha-" + documentId);
        for (int i = 0; i < chunks; i++) {
            db.insertChunk(new ChunkRow(documentId + "-c" + i, documentId, courseId, i,
                    i + 1, i + 1, "SLIDE", relPath,
                    "这是用于测试的课程片段内容第 " + i + " 段，长度足够生成规则摘要。",
                    10, null, "了解"));
        }
    }

    static IndexJobRow awaitTerminal(Db db, String courseId) {
        long deadline = System.currentTimeMillis() + TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            IndexJobRow job = db.currentIndexJob(courseId);
            if (job != null && !"RUNNING".equals(job.status())) {
                return job;
            }
            sleep(20);
        }
        throw new AssertionError("索引在 " + TIMEOUT_MS + "ms 内未进入终态");
    }

    static String queryString(Path dir, String sql) throws Exception {
        try (Connection conn = DriverManager.getConnection(
                "jdbc:sqlite:" + dir.resolve("examhelper.db").toAbsolutePath());
             Statement st = conn.createStatement();
             java.sql.ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    static void executeSql(Path dir, String sql) throws Exception {
        try (Connection conn = DriverManager.getConnection(
                "jdbc:sqlite:" + dir.resolve("examhelper.db").toAbsolutePath());
             Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static final class CountingLlm extends LlmClient {
        private final AtomicInteger calls = new AtomicInteger();
        private final boolean fail;

        CountingLlm(ExamHelperProperties props, Db db, boolean fail) {
            super(props, db);
            this.fail = fail;
        }

        int calls() {
            return calls.get();
        }

        @Override
        public boolean available() {
            return true;
        }

        @Override
        public LlmResult chat(String userId, String indexRunId, String taskId, String agent,
                              String chapter, String tier, String system, String user,
                              boolean jsonMode, int maxTokens) {
            calls.incrementAndGet();
            if (fail) {
                throw new IllegalStateException("llm down");
            }
            return new LlmResult("{\"items\":[]}", "flash", 10, 0, 5);
        }
    }

    static final class RecordingLlm extends LlmClient {
        private final AtomicInteger calls = new AtomicInteger();
        private final java.util.List<String> requests =
                java.util.Collections.synchronizedList(new java.util.ArrayList<>());

        RecordingLlm(ExamHelperProperties props, Db db) {
            super(props, db);
        }

        int calls() {
            return calls.get();
        }

        java.util.List<String> requests() {
            synchronized (requests) {
                return new java.util.ArrayList<>(requests);
            }
        }

        @Override
        public boolean available() {
            return true;
        }

        @Override
        public LlmResult chat(String userId, String indexRunId, String taskId, String agent,
                              String chapter, String tier, String system, String user,
                              boolean jsonMode, int maxTokens) {
            calls.incrementAndGet();
            requests.add(user);
            return new LlmResult("{\"items\":[]}", "flash", 10, 0, 5);
        }
    }

    static final class BlockingIndexer extends ChunkIndexer {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        private final int total;

        BlockingIndexer(Db db, LlmClient llm, ExamHelperProperties props, int total) {
            super(db, llm, props);
            this.total = total;
        }

        @Override
        public Result index(String courseId, String ownerId, String indexRunId,
                            ProgressListener listener) {
            listener.onPlanned(total, 0, 1);
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new Result("offline", total, 0, 0, 0, 0, 0, true);
        }
    }
}