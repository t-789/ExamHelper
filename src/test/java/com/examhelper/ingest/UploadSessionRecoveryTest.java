package com.examhelper.ingest;

import static com.examhelper.ingest.UploadTestData.MIB;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.config.ExamHelperProperties;
import com.examhelper.config.UploadProperties;
import com.examhelper.index.IndexExecutionRegistry;
import com.examhelper.index.IndexRecoveryService;
import com.examhelper.model.Models.Course;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.store.Db;
import com.examhelper.web.ApiException;
import com.examhelper.web.dto.CreateUploadSessionRequest;
import com.examhelper.web.dto.UploadSessionResponse;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.util.unit.DataSize;

/** 6.4：重启后已确认分片可查、MERGING 恢复可幂等完成、过期清理与活动会话保护。 */
class UploadSessionRecoveryTest {

    private static final String OWNER = "u-recovery";
    private static final UploadProperties UPLOAD_PROPS =
            new UploadProperties(DataSize.ofMegabytes(8), 24, 60);

    @TempDir
    Path dir;

    private final List<ExecutorService> executors = new ArrayList<>();
    private UploadStorage storage;

    @AfterEach
    void shutdown() {
        executors.forEach(ExecutorService::shutdownNow);
    }

    @Test
    void confirmedChunksSurviveRestartAndOnlyMissingChunksAreUploaded() throws Exception {
        Ctx first = open();
        seedCourse(first.db(), "c-restart");
        byte[] c0 = UploadTestData.randomBytes(MIB, 1);
        byte[] c2 = UploadTestData.randomBytes(5, 2);
        String uploadId = create(first, "c-restart", "materials.zip", 2L * MIB + 5, 3);
        first.service().receiveChunk("c-restart", OWNER, uploadId, 0,
                stream(c0), c0.length, null);
        first.service().receiveChunk("c-restart", OWNER, uploadId, 2,
                stream(c2), c2.length, null);

        Ctx restarted = open();
        UploadSessionResponse detail = restarted.service().detail("c-restart", OWNER, uploadId);
        assertEquals(2, detail.receivedChunks());
        assertEquals(List.of(0, 2), detail.confirmedChunks());
        assertEquals(3, detail.totalChunks());
        assertTrue(Files.isRegularFile(storage.chunkFile(uploadId, 0)));
        assertTrue(Files.isRegularFile(storage.chunkFile(uploadId, 2)));

        byte[] c1 = UploadTestData.randomBytes(MIB, 3);
        var ack = restarted.service().receiveChunk("c-restart", OWNER, uploadId, 1,
                stream(c1), c1.length, null);
        assertEquals(3, ack.receivedChunks());
        assertEquals(false, ack.duplicate());
        assertEquals(3, restarted.db().countUploadChunks(uploadId));
    }

    @Test
    void mergingWithoutImportJobResumesAndReusesVerifiedMergeFile() throws Exception {
        Ctx first = open();
        seedCourse(first.db(), "c-resume");
        byte[] zip = UploadTestData.smallValidZip();
        String uploadId = create(first, "c-resume", "materials.zip", zip.length, 1);
        first.service().receiveChunk("c-resume", OWNER, uploadId, 0,
                stream(zip), zip.length, null);

        Files.createDirectories(storage.sessionDir(uploadId));
        Files.write(storage.mergedFile(uploadId), zip);
        assertEquals(1, first.db().markUploadMerging(uploadId, System.currentTimeMillis()));
        Path staleTemp = storage.sessionDir(uploadId).resolve("merged.tmp-stale");
        Files.write(staleTemp, new byte[]{1, 2, 3});

        Ctx restarted = open();
        new IndexRecoveryService(restarted.db(), new IndexExecutionRegistry(),
                restarted.service()).recover();

        assertEquals("UPLOADING", restarted.db().getUploadSession(uploadId).status());
        assertEquals(UploadTestData.sha256(zip),
                restarted.db().getUploadSession(uploadId).archiveSha256(),
                "完整合并文件应被哈希复核并保留");
        assertFalse(Files.exists(staleTemp), "不完整临时文件应被清理");
        assertTrue(Files.isRegularFile(storage.mergedFile(uploadId)));

        // 分片内容被破坏：若重新拼接会得到不同整包哈希并失败，复用合并文件则应成功。
        Files.write(storage.chunkFile(uploadId, 0),
                UploadTestData.randomBytes(zip.length, 99));
        var done = restarted.service().complete("c-resume", OWNER, uploadId);
        assertEquals("COMPLETED", done.status().name());
        assertEquals(UploadTestData.sha256(zip), done.archiveSha256());
        assertNotNull(done.importJobId());
        awaitImportDone(restarted, "c-resume");

        var duplicate = restarted.service().complete("c-resume", OWNER, uploadId);
        assertEquals(done.importJobId(), duplicate.importJobId());
        assertTrue(duplicate.duplicate());
        assertEquals(1, count("SELECT COUNT(*) FROM import_job WHERE upload_session_id='"
                + uploadId + "'"));
        assertTrue(documents(restarted, "c-resume").stream()
                .anyMatch(d -> d.relPath().equals("课件/第一章.docx") && "OK".equals(d.status())));
    }

    @Test
    void expiredSessionsReturn410AndFilesAreRemovedWhileActiveSurvive() throws Exception {
        Ctx first = open();
        seedCourse(first.db(), "c-expire");
        byte[] zip = UploadTestData.smallValidZip();
        String expiredId = create(first, "c-expire", "expired.zip", zip.length, 1);
        String activeId = create(first, "c-expire", "active.zip", zip.length, 1);
        first.service().receiveChunk("c-expire", OWNER, expiredId, 0,
                stream(zip), zip.length, null);
        first.service().receiveChunk("c-expire", OWNER, activeId, 0,
                stream(zip), zip.length, null);
        sql("UPDATE upload_session SET expires_at=1 WHERE upload_id='" + expiredId + "'");

        Ctx restarted = open();
        UploadSessionCleanup cleanup = new UploadSessionCleanup(restarted.db(), storage);
        assertEquals(1, cleanup.cleanupExpired());
        assertEquals("EXPIRED", restarted.db().getUploadSession(expiredId).status());
        assertEquals(0, restarted.db().countUploadChunks(expiredId));
        assertFalse(Files.exists(storage.sessionDir(expiredId)), "过期会话分片应被清理");

        assertEquals("UPLOADING", restarted.db().getUploadSession(activeId).status());
        assertEquals(1, restarted.db().countUploadChunks(activeId));
        assertTrue(Files.isRegularFile(storage.chunkFile(activeId, 0)),
                "活动会话不得被误清");
        assertEquals(0, cleanup.cleanupExpired());

        ApiException expired = assertThrows(ApiException.class,
                () -> restarted.service().detail("c-expire", OWNER, expiredId));
        assertEquals(410, expired.status());
        assertEquals("UPLOAD_SESSION_EXPIRED", expired.code());
        assertEquals(1, restarted.service().detail("c-expire", OWNER, activeId)
                .confirmedChunks().size());
    }

    @Test
    void completedSessionKeepsMetadataOnly() throws Exception {
        Ctx first = open();
        seedCourse(first.db(), "c-complete");
        byte[] zip = UploadTestData.smallValidZip();
        String uploadId = create(first, "c-complete", "materials.zip", zip.length, 1);
        first.service().receiveChunk("c-complete", OWNER, uploadId, 0,
                stream(zip), zip.length, null);
        var done = first.service().complete("c-complete", OWNER, uploadId);
        assertEquals("COMPLETED", done.status().name());
        awaitImportDone(first, "c-complete");

        Ctx restarted = open();
        new UploadSessionCleanup(restarted.db(), storage).cleanupExpired();
        var row = restarted.db().getUploadSession(uploadId);
        assertEquals("COMPLETED", row.status());
        assertEquals(done.importJobId(), row.importJobId());
        assertEquals(UploadTestData.sha256(zip), row.archiveSha256());
        assertEquals(0, restarted.db().countUploadChunks(uploadId));
        assertFalse(Files.exists(storage.chunkDir(uploadId)));
        assertFalse(Files.exists(storage.mergedFile(uploadId)));
    }

    // ---------------- 手工装配与工具 ----------------

    private Ctx open() {
        ExamHelperProperties props = props();
        Db db = new Db(props);
        db.init();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        executors.add(executor);
        IngestService ingest = new IngestService(db, props, executor);
        UploadStorage sharedStorage = storage();
        CourseContentGuard guard = new CourseContentGuard(db, ingest,
                new IndexExecutionRegistry());
        UploadSessionService service = new UploadSessionService(db, UPLOAD_PROPS, sharedStorage,
                ingest, guard);
        return new Ctx(db, service, ingest);
    }

    private UploadStorage storage() {
        if (storage == null) {
            storage = new UploadStorage(props());
        }
        return storage;
    }

    private String create(Ctx ctx, String courseId, String fileName, long fileSize,
                          int totalChunks) {
        return ctx.service().create(courseId, OWNER, new CreateUploadSessionRequest(fileName,
                fileSize, 1_700_000_000_000L, MIB, totalChunks, UUID.randomUUID())).uploadId();
    }

    private void seedCourse(Db db, String courseId) {
        db.insertCourse(new Course(courseId, "恢复课程-" + courseId, "HARD",
                System.currentTimeMillis()), OWNER);
    }

    private void sql(String statement) throws Exception {
        try (Connection conn = DriverManager.getConnection(
                "jdbc:sqlite:" + dbFile());
             Statement st = conn.createStatement()) {
            st.execute(statement);
        }
    }

    private long count(String sql) throws Exception {
        try (Connection conn = DriverManager.getConnection(
                "jdbc:sqlite:" + dbFile());
             Statement st = conn.createStatement();
             var rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    private List<DocumentRow> documents(Ctx ctx, String courseId) {
        return ctx.db().listDocuments(courseId);
    }

    private void awaitImportDone(Ctx ctx, String courseId) {
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            String state = ctx.ingest().stateOf(courseId).status();
            if ("DONE".equals(state)) {
                return;
            }
            assertEquals(false, "FAILED".equals(state), "导入失败");
            sleep(50);
        }
        throw new AssertionError("等待导入完成超时");
    }

    private Path dbFile() {
        return dir.resolve("examhelper.db").toAbsolutePath();
    }

    private ExamHelperProperties props() {
        return new ExamHelperProperties(dir.toString(), "",
                new ExamHelperProperties.Llm("http://127.0.0.1:1/v1", "", "flash", "pro",
                        5, "true", 1),
                new ExamHelperProperties.Index(2, 3, "auto", 1024),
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

    private static InputStream stream(byte[] data) {
        return new ByteArrayInputStream(data);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private record Ctx(Db db, UploadSessionService service, IngestService ingest) {
    }
}