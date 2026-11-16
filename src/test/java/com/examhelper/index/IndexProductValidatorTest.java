package com.examhelper.index;

import static com.examhelper.index.IndexTestSupport.awaitTerminal;
import static com.examhelper.index.IndexTestSupport.openDb;
import static com.examhelper.index.IndexTestSupport.props;
import static com.examhelper.index.IndexTestSupport.seedCourse;
import static com.examhelper.index.IndexTestSupport.seedFile;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.billing.QuotaService;
import com.examhelper.config.ExamHelperProperties;
import com.examhelper.config.IndexBudgetProperties;
import com.examhelper.llm.LlmClient;
import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.IndexJobRow;
import com.examhelper.model.Models.IndexRunRow;
import com.examhelper.model.Models.KnowledgeMapRow;
import com.examhelper.store.Db;
import com.examhelper.util.Json;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 产物校验：空地图/结构无效/蓝图失败不 DONE，mapComplete 仅在两产物校验通过后写入。 */
class IndexProductValidatorTest {

    @TempDir
    Path dir;

    @Test
    void emptyKnowledgeMapNeverBecomesDone() {
        Db db = openDb(dir, 2);
        String courseId = "c-empty-map";
        seedCourse(db, courseId);
        ExamHelperProperties properties = props(dir, 2);
        ExecutorService executor = IndexTestSupport.executor();
        try {
            IndexService service = IndexTestSupport.service(db, properties, executor,
                    new ChunkIndexer(db, new LlmClient(properties, db), properties),
                    new IndexExecutionRegistry(), new IndexSnapshotStore(db));
            service.start(courseId);
            IndexJobRow job = awaitTerminal(db, courseId);

            assertEquals("FAILED", job.status(), "空地图不得标记完成");
            assertEquals(IndexProductValidator.MAP_INVALID, job.lastError());
            assertFalse(job.mapComplete());
            assertNotNull(db.latestKnowledgeMap(courseId), "地图记录可以落库，但不得标完成");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void invalidMapStructureFailsAndKeepsIndexedChunks() {
        Db db = openDb(dir, 2);
        String courseId = "c-bad-map";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "a.pptx", 2);
        ExamHelperProperties properties = props(dir, 2);
        KnowledgeMapBuilder mapBuilder = new KnowledgeMapBuilder(db) {
            @Override
            public KnowledgeMapRow build(String id) {
                db.saveKnowledgeMap(id,
                        "{\"chapters\":[{\"name\":\"第一章\",\"sections\":[]}]}", 1, 10);
                return db.latestKnowledgeMap(id);
            }
        };
        ExecutorService executor = IndexTestSupport.executor();
        try {
            IndexService service = serviceWith(db, properties, executor,
                    new ChunkIndexer(db, new LlmClient(properties, db), properties),
                    mapBuilder, new ExamBlueprintBuilder(db));
            service.start(courseId);
            IndexJobRow job = awaitTerminal(db, courseId);

            assertEquals("FAILED", job.status());
            assertEquals(IndexProductValidator.MAP_INVALID, job.lastError());
            assertFalse(job.mapComplete(), "结构无效的地图不得写 mapComplete=true");
            assertNull(db.getExamBlueprint(courseId), "地图校验失败不得继续构建蓝图");
            assertEquals(2, db.indexedChunkIds(courseId).size(), "已索引片段必须保留");
            assertEquals(2, job.processedChunks());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void blueprintWriteFailureFailsWithoutMapComplete() {
        Db db = openDb(dir, 2);
        String courseId = "c-blueprint-fail";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "a.pptx", 2);
        ExamHelperProperties properties = props(dir, 2);
        ExamBlueprintBuilder failing = new ExamBlueprintBuilder(db) {
            @Override
            public String build(String id) {
                throw new IllegalStateException("blueprint write failed");
            }
        };
        ExecutorService executor = IndexTestSupport.executor();
        try {
            IndexService service = serviceWith(db, properties, executor,
                    new ChunkIndexer(db, new LlmClient(properties, db), properties),
                    new KnowledgeMapBuilder(db), failing);
            service.start(courseId);
            IndexJobRow job = awaitTerminal(db, courseId);

            assertEquals("FAILED", job.status(), "蓝图失败不得 DONE");
            assertEquals("INDEX_EXAM_BLUEPRINT_FAILED", job.lastError());
            assertFalse(job.mapComplete());
            assertTrue(job.mapVersion() > 0, "最近地图版本保留可见");
            assertNull(db.getExamBlueprint(courseId));
            assertEquals(2, db.indexedChunkIds(courseId).size(), "已索引片段必须保留");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void invalidBlueprintStructureFails() {
        Db db = openDb(dir, 2);
        String courseId = "c-bad-blueprint";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "a.pptx", 1);
        ExamHelperProperties properties = props(dir, 2);
        ExamBlueprintBuilder invalid = new ExamBlueprintBuilder(db) {
            @Override
            public String build(String id) {
                String json = "{\"items\":[{\"chapter\":\"\",\"chunkCount\":0,"
                        + "\"sourceFiles\":[]}]}";
                db.saveExamBlueprint(id, json);
                return json;
            }
        };
        ExecutorService executor = IndexTestSupport.executor();
        try {
            IndexService service = serviceWith(db, properties, executor,
                    new ChunkIndexer(db, new LlmClient(properties, db), properties),
                    new KnowledgeMapBuilder(db), invalid);
            service.start(courseId);
            IndexJobRow job = awaitTerminal(db, courseId);

            assertEquals("FAILED", job.status());
            assertEquals(IndexProductValidator.BLUEPRINT_INVALID, job.lastError());
            assertFalse(job.mapComplete());
            assertEquals(1, db.indexedChunkIds(courseId).size());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void noExamDocumentsAllowsEmptyItemsBlueprintAndDone() throws Exception {
        Db db = openDb(dir, 2);
        String courseId = "c-empty-blueprint";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "第一章/a.pptx", 2);
        ExamHelperProperties properties = props(dir, 2);
        ExecutorService executor = IndexTestSupport.executor();
        try {
            IndexService service = IndexTestSupport.service(db, properties, executor,
                    new ChunkIndexer(db, new LlmClient(properties, db), properties),
                    new IndexExecutionRegistry(), new IndexSnapshotStore(db));
            service.start(courseId);
            IndexJobRow job = awaitTerminal(db, courseId);

            assertEquals("DONE", job.status());
            assertTrue(job.mapComplete(), "地图与合法空蓝图都通过后 DONE 必须 mapComplete");
            assertTrue(job.mapVersion() > 0);
            assertNull(job.stopReason());
            JsonNode blueprint = Json.MAPPER.readTree(db.getExamBlueprint(courseId));
            assertTrue(blueprint.path("items").isArray());
            assertEquals(0, blueprint.path("items").size(), "无真题/作业时 items=[] 合法");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void retryAfterBlueprintFailureSkipsIndexedChunksAndRebuildsProducts() {
        Db db = openDb(dir, 2);
        String courseId = "c-retry-products";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "a.pptx", 4);
        ExamHelperProperties properties = props(dir, 2);
        IndexTestSupport.RecordingLlm llm = new IndexTestSupport.RecordingLlm(properties, db);
        ExamBlueprintBuilder failing = new ExamBlueprintBuilder(db) {
            @Override
            public String build(String id) {
                throw new IllegalStateException("blueprint unavailable");
            }
        };
        ExecutorService executor = IndexTestSupport.executor();
        try {
            IndexService first = serviceWith(db, properties, executor,
                    new ChunkIndexer(db, llm, properties), new KnowledgeMapBuilder(db), failing);
            first.start(courseId);
            IndexJobRow failed = awaitTerminal(db, courseId);
            assertEquals("FAILED", failed.status());
            assertEquals(2, llm.calls());
            assertEquals(4, db.indexedChunkIds(courseId).size());
            assertEquals(1, failed.mapVersion());
            String firstRunId = failed.currentRunId();

            IndexService retry = IndexTestSupport.service(db, properties, executor,
                    new ChunkIndexer(db, llm, properties), new IndexExecutionRegistry(),
                    new IndexSnapshotStore(db));
            retry.start(courseId);
            IndexJobRow done = awaitTerminal(db, courseId);

            assertEquals("DONE", done.status());
            assertEquals("FAILED", db.getIndexRun(firstRunId).status(), "旧 run 终态不得改写");
            IndexRunRow resumed = db.getIndexRun(done.currentRunId());
            assertEquals(4, resumed.startProcessed());
            assertEquals(0, resumed.runProcessed(), "重试只重建产物，不重复索引片段");
            assertEquals(2, llm.calls(), "重试不得再次调用 Indexer");
            assertTrue(done.mapComplete());
            assertEquals(2, done.mapVersion(), "重试只重建产物，地图版本递增");
            assertNotNull(db.getExamBlueprint(courseId));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void examBlueprintItemsAreTraceableToSourceFiles() throws Exception {
        Db db = openDb(dir, 2);
        String courseId = "c-exam-blueprint";
        seedCourse(db, courseId);
        seedRoleFile(db, courseId, "e1", "真题/2023真题.pptx", "EXAM", 1);
        seedFile(db, courseId, "d1", "第一章/a.pptx", 1);
        ExamHelperProperties properties = props(dir, 2);
        ExecutorService executor = IndexTestSupport.executor();
        try {
            IndexService service = IndexTestSupport.service(db, properties, executor,
                    new ChunkIndexer(db, new LlmClient(properties, db), properties),
                    new IndexExecutionRegistry(), new IndexSnapshotStore(db));
            service.start(courseId);
            IndexJobRow job = awaitTerminal(db, courseId);

            assertEquals("DONE", job.status());
            JsonNode blueprint = Json.MAPPER.readTree(db.getExamBlueprint(courseId));
            JsonNode items = blueprint.path("items");
            assertEquals(1, items.size());
            assertFalse(items.get(0).path("chapter").asText("").isBlank());
            assertTrue(items.get(0).path("chunkCount").asInt(0) > 0);
            assertEquals("真题/2023真题.pptx",
                    items.get(0).path("sourceFiles").get(0).asText(""));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void validatorRejectsForeignChunksAndIncompleteCoverage() {
        Db db = openDb(dir, 2);
        String courseId = "c-validator";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "a.pptx", 2);
        IndexProductValidator validator = new IndexProductValidator(db);
        String foreign = "{\"chapters\":[{\"name\":\"第一章\",\"sections\":[{\"documentId\":"
                + "\"d1\",\"documentPath\":\"a.pptx\",\"chunkIds\":[\"foreign\"],"
                + "\"points\":[{\"chunkId\":\"foreign\"}]}]}]}";
        db.saveKnowledgeMap(courseId, foreign, 1, 10);
        KnowledgeMapRow foreignRow = db.latestKnowledgeMap(courseId);
        assertFalse(validator.validateKnowledgeMap(courseId, foreignRow).valid(),
                "节点 chunkId 不属于本次导入时必须判无效");

        String partial = "{\"chapters\":[{\"name\":\"第一章\",\"sections\":[{\"documentId\":"
                + "\"d1\",\"documentPath\":\"a.pptx\",\"chunkIds\":[\"d1-c0\"],"
                + "\"points\":[{\"chunkId\":\"d1-c0\"}]}]}]}";
        db.saveKnowledgeMap(courseId, partial, 1, 10);
        KnowledgeMapRow partialRow = db.latestKnowledgeMap(courseId);
        assertFalse(validator.validateKnowledgeMap(courseId, partialRow).valid(),
                "地图覆盖必须与计划 chunk 集合一致");

        assertTrue(validator.validateExamBlueprint(courseId, "{\"items\":[]}").valid());
        assertEquals(IndexProductValidator.BLUEPRINT_INVALID,
                validator.validateExamBlueprint(courseId, "{}").error());
        assertEquals(IndexProductValidator.BLUEPRINT_INVALID,
                validator.validateExamBlueprint(courseId, "not-json").error());
    }

    private static IndexService serviceWith(Db db, ExamHelperProperties properties,
                                            ExecutorService executor, ChunkIndexer indexer,
                                            KnowledgeMapBuilder mapBuilder,
                                            ExamBlueprintBuilder blueprintBuilder) {
        return new IndexService(indexer, mapBuilder, blueprintBuilder,
                new IndexProductValidator(db), db, new QuotaService(db, properties),
                new IndexBudgetProperties(120000),
                new com.examhelper.billing.StopReasonArbiter(db),
                new IndexExecutionRegistry(), new IndexSnapshotStore(db), executor);
    }

    private static void seedRoleFile(Db db, String courseId, String documentId, String relPath,
                                     String role, int chunks) {
        db.insertDocument(new DocumentRow(documentId, courseId, relPath, "pptx", role,
                1, 100, 100, 0, null, "OK", 100, 0, 0), "sha-" + documentId);
        for (int i = 0; i < chunks; i++) {
            db.insertChunk(new ChunkRow(documentId + "-c" + i, documentId, courseId, i,
                    i + 1, i + 1, "SLIDE", relPath,
                    "这是用于测试的课程片段内容第 " + i + " 段，长度足够生成规则摘要。",
                    10, null, "了解"));
        }
    }

}