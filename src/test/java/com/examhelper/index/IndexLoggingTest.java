package com.examhelper.index;

import static com.examhelper.index.IndexTestSupport.awaitTerminal;
import static com.examhelper.index.IndexTestSupport.openDb;
import static com.examhelper.index.IndexTestSupport.props;
import static com.examhelper.index.IndexTestSupport.seedCourse;
import static com.examhelper.index.IndexTestSupport.seedFile;
import static com.examhelper.index.IndexTestSupport.sleep;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.examhelper.config.ExamHelperProperties;
import com.examhelper.index.IndexSnapshotStore.BatchStart;
import com.examhelper.llm.LlmClient;
import com.examhelper.store.Db;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

/** 结构化日志：索引批/对账/终态/恢复/停止可按 course/job/run 定位且不含绝对路径。 */
class IndexLoggingTest {

    @TempDir
    Path dir;

    @Test
    void batchAndTerminalLogsCarryCourseJobRunBatchAndRelativeFiles() {
        Db db = openDb(dir, 4);
        String courseId = "c-log";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "第一章/a.pptx", 1);
        seedFile(db, courseId, "d2", "第一章/b.pptx", 1);
        seedFile(db, courseId, "d3", "第一章/c.pptx", 1);
        seedFile(db, courseId, "d4", "第一章/d.pptx", 1);
        ExamHelperProperties properties = props(dir, 4);
        ListAppender<ILoggingEvent> appender = attach(IndexService.class, ChunkIndexer.class);
        ExecutorService executor = IndexTestSupport.executor();
        try {
            IndexService service = IndexTestSupport.service(db, properties, executor,
                    new ChunkIndexer(db, new LlmClient(properties, db), properties),
                    new IndexExecutionRegistry(), new IndexSnapshotStore(db));
            service.start(courseId);
            awaitTerminal(db, courseId);

            ILoggingEvent batch = awaitEvent(appender, "index batch start");
            assertNotNull(batch);
            assertEquals(courseId, batch.getMDCPropertyMap().get("courseId"));
            assertNotNull(batch.getMDCPropertyMap().get("jobId"));
            assertNotNull(batch.getMDCPropertyMap().get("runId"));
            String message = batch.getFormattedMessage();
            assertTrue(message.contains("batch=1/1"), "批日志必须带 batch=i/n");
            assertTrue(message.contains("chunks=4"));
            assertTrue(message.contains("等 4 个文件"), "文件预览最多 3 个并汇总剩余数");
            assertTrue(message.contains("第一章/"), "文件使用相对路径展示");

            ILoggingEvent reconcile = awaitEvent(appender, "index reconcile");
            assertNotNull(reconcile);
            assertTrue(reconcile.getFormattedMessage().contains("remaining="));

            ILoggingEvent snapshot = awaitEvent(appender, "index snapshot");
            assertNotNull(snapshot);
            assertTrue(snapshot.getFormattedMessage().contains("snapshotRevision="));
            assertTrue(snapshot.getFormattedMessage().contains("batch=1/1"));

            ILoggingEvent terminal = awaitEvent(appender, "index terminal");
            assertNotNull(terminal);
            assertTrue(terminal.getFormattedMessage().contains("status=DONE"));
            assertTrue(terminal.getFormattedMessage().contains("jobId="));
            assertTrue(terminal.getFormattedMessage().contains("runId="));

            String absolute = dir.toAbsolutePath().toString();
            for (ILoggingEvent event : snapshot(appender)) {
                assertFalse(event.getFormattedMessage().contains(absolute),
                        "日志不得输出绝对路径");
            }
        } finally {
            detach(appender, IndexService.class, ChunkIndexer.class);
            executor.shutdownNow();
        }
    }

    @Test
    void recoveryLogCarriesFromToStatusAndSnapshotRevision() {
        Db db = openDb(dir, 2);
        String courseId = "c-log-recovery";
        seedCourse(db, courseId);
        long now = System.currentTimeMillis();
        db.createIndexJob("job-recovery", courseId, null, 2, 0, 1, 0, 120000, "offline", now);
        db.createIndexRun("run-recovery", "job-recovery", 1, null, 0, now);
        db.markIndexJobCurrentRun("job-recovery", "run-recovery", now);
        new IndexSnapshotStore(db).saveBatchStart(new BatchStart("job-recovery", "run-recovery",
                "CHUNK_INDEX", 1, 1, "[\"a.pptx\"]", 0, 2, 0, 1, 0, 0, now));
        ListAppender<ILoggingEvent> appender = attach(IndexRecoveryService.class);
        try {
            new IndexRecoveryService(db, new IndexExecutionRegistry()).recover();

            ILoggingEvent event = awaitEvent(appender, "index recovery course=");
            assertNotNull(event);
            String message = event.getFormattedMessage();
            assertTrue(message.contains("fromStatus=RUNNING"));
            assertTrue(message.contains("toStatus=INTERRUPTED"));
            assertTrue(message.contains("snapshotRevision=1"));
            assertTrue(message.contains("phase=CHUNK_INDEX"));
            assertEquals(courseId, event.getMDCPropertyMap().get("courseId"));
            assertEquals("job-recovery", event.getMDCPropertyMap().get("jobId"));
            assertEquals("run-recovery", event.getMDCPropertyMap().get("runId"));
        } finally {
            detach(appender, IndexRecoveryService.class);
        }
    }

    @Test
    void stopLogsCarryFirstCandidateAndFinalReason() throws Exception {
        Db db = openDb(dir, 1);
        String courseId = "c-log-stop";
        seedCourse(db, courseId);
        seedFile(db, courseId, "d1", "a.pptx", 1);
        ExamHelperProperties properties = props(dir, 1);
        IndexTestSupport.BlockingIndexer indexer = new IndexTestSupport.BlockingIndexer(
                db, new LlmClient(properties, db), properties, 1);
        ListAppender<ILoggingEvent> appender = attach(IndexService.class);
        ExecutorService executor = IndexTestSupport.executor();
        try {
            IndexService service = IndexTestSupport.service(db, properties, executor, indexer,
                    new IndexExecutionRegistry(), new IndexSnapshotStore(db));
            service.start(courseId);
            assertTrue(indexer.entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
            service.stop(courseId);

            ILoggingEvent candidate = awaitEvent(appender, "index stop candidate");
            assertNotNull(candidate);
            assertTrue(candidate.getFormattedMessage().contains("reason=USER_STOPPED"));
            assertTrue(candidate.getFormattedMessage().contains("accepted=1"));

            indexer.release.countDown();
            awaitTerminal(db, courseId);
            ILoggingEvent terminal = awaitEvent(appender, "stopReason=USER_STOPPED");
            assertNotNull(terminal, "终态日志必须记录最终停止原因");
            assertTrue(terminal.getFormattedMessage().contains("status=PARTIAL"));
        } finally {
            indexer.release.countDown();
            detach(appender, IndexService.class);
            executor.shutdownNow();
        }
    }

    private static ListAppender<ILoggingEvent> attach(Class<?>... types) {
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        for (Class<?> type : types) {
            ((Logger) LoggerFactory.getLogger(type)).addAppender(appender);
        }
        return appender;
    }

    private static void detach(ListAppender<ILoggingEvent> appender, Class<?>... types) {
        for (Class<?> type : types) {
            ((Logger) LoggerFactory.getLogger(type)).detachAppender(appender);
        }
    }

    private static ILoggingEvent awaitEvent(ListAppender<ILoggingEvent> appender, String marker) {
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            ILoggingEvent found = find(appender, marker);
            if (found != null) {
                return found;
            }
            sleep(20);
        }
        return find(appender, marker);
    }

    private static ILoggingEvent find(ListAppender<ILoggingEvent> appender, String marker) {
        synchronized (appender.list) {
            for (ILoggingEvent event : new ArrayList<>(appender.list)) {
                if (event.getFormattedMessage().contains(marker)) {
                    return event;
                }
            }
        }
        return null;
    }

    private static List<ILoggingEvent> snapshot(ListAppender<ILoggingEvent> appender) {
        synchronized (appender.list) {
            return new ArrayList<>(appender.list);
        }
    }
}