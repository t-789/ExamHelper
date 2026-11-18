package com.examhelper.index;

import static com.examhelper.index.IndexTestSupport.awaitTerminal;
import static com.examhelper.index.IndexTestSupport.seedFile;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.examhelper.billing.QuotaService;
import com.examhelper.billing.StopReasonArbiter;
import com.examhelper.config.ExamHelperProperties;
import com.examhelper.config.IndexBudgetProperties;
import com.examhelper.llm.LlmClient;
import com.examhelper.model.Models.Course;
import com.examhelper.model.Models.IndexJobRow;
import com.examhelper.store.Db;
import com.examhelper.support.StubLlmServer;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class IndexBudgetConfigTest {

    @TempDir
    Path dir;

    @Test
    void legacyBudgetDoesNotStopIndex() throws Exception {
        try (StubLlmServer stub = new StubLlmServer()) {
            stub.requestAware().usage(100, 0, 50);
            ExamHelperProperties props = properties(stub.baseUrl(), 1);
            Db db = openDb(props);
            db.insertCourse(new Course("c-budget", "预算已移除", "HARD",
                    System.currentTimeMillis()), null);
            seedFile(db, "c-budget", "d1", "a.pptx", 2);
            ExecutorService executor = IndexTestSupport.executor();
            try {
                IndexService service = service(db, props, 1, executor);
                service.start("c-budget");
                IndexJobRow job = awaitTerminal(db, "c-budget");

                assertEquals("DONE", job.status(), "旧预算值不得停止新索引任务");
                assertNull(job.stopReason());
                assertEquals(2, job.processedChunks());
                assertEquals(0, job.tokenBudget(), "新任务不再写单任务预算");
                assertEquals(2, stub.calls());
                for (String body : stub.requestBodies()) {
                    var request = com.examhelper.util.Json.MAPPER.readTree(body);
                    assertFalse(request.has("max_tokens"));
                    assertFalse(request.has("max_completion_tokens"));
                }
            } finally {
                executor.shutdownNow();
            }
        }
    }

    private ExamHelperProperties properties(String baseUrl, int batchSize) {
        return new ExamHelperProperties(
                dir.toString(), "",
                new ExamHelperProperties.Llm(baseUrl, "test-key", "flash", "pro",
                        5, "false", 1),
                new ExamHelperProperties.Index(batchSize, 3, "auto", 1024),
                new ExamHelperProperties.Plan(4000, "standard", 30),
                new ExamHelperProperties.Retrieve(8),
                new ExamHelperProperties.Write(1024, 12000),
                new ExamHelperProperties.Review(false, 0, 400, ""),
                new ExamHelperProperties.Quota(false, 1, 200000, 1, 2000000),
                new ExamHelperProperties.Baseline(0.7, 0.7),
                new ExamHelperProperties.Auth(false, 168, 5, 15, "admin", "", 1000,
                        false, false),
                new ExamHelperProperties.Invite(8, 0, 10, false));
    }

    private Db openDb(ExamHelperProperties props) {
        Db db = new Db(props);
        db.init();
        return db;
    }

    private static IndexService service(Db db, ExamHelperProperties props, int ignoredBudget,
                                        ExecutorService executor) {
        return new IndexService(new ChunkIndexer(db, new LlmClient(props, db), props),
                new KnowledgeMapBuilder(db), new ExamBlueprintBuilder(db),
                new IndexProductValidator(db), db, new QuotaService(db, props),
                new IndexBudgetProperties(ignoredBudget), new StopReasonArbiter(db),
                new IndexExecutionRegistry(), new IndexSnapshotStore(db), executor);
    }
}
