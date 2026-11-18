package com.examhelper.ingest;

import com.examhelper.config.ExamHelperProperties;
import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.ImportJobRow;
import com.examhelper.store.Db;
import com.examhelper.util.Json;
import com.examhelper.web.ApiException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

/**
 * 资料接入：白名单过滤 → 抽取 → 清洗 → 去重 → 分块 → 入库。
 * 全程不调用 LLM（零 token），为后续按章生成准备可溯源的材料。
 * 单文件在事务中写入，失败不留 PROCESSING 僵尸行。
 */
@Service
public class IngestService {

    private static final Logger log = LoggerFactory.getLogger(IngestService.class);
    private static final long MAX_FILE_BYTES = 100L * 1024 * 1024;
    private static final long MAX_ZIP_BYTES = 800L * 1024 * 1024;
    private static final int MAX_SKIP_ROWS = 300;

    public record ImportState(String status, String message, int total, int done, String phase) {
        public ImportState(String status, String message, int total, int done) {
            this(status, message, total, done, status);
        }
    }

    /** zip 安全检查失败：合并路径据此映射 400/413，整包上传路径仍记为导入失败。 */
    public static class ZipRejectedException extends RuntimeException {
        private final String code;

        public ZipRejectedException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    private final Db db;
    private final ExamHelperProperties props;
    private final ExecutorService executor;
    private final ImportSourceStorage sourceStorage;
    private final Map<String, ImportState> states = new ConcurrentHashMap<>();

    /** 兼容既有手工装配测试：不接入失败来源留存。 */
    public IngestService(Db db, ExamHelperProperties props, ExecutorService executor) {
        this(db, props, executor, null);
    }

    @Autowired
    public IngestService(Db db, ExamHelperProperties props,
                         @Qualifier("ingestExecutor") ExecutorService executor,
                         ImportSourceStorage sourceStorage) {
        this.db = db;
        this.props = props;
        this.executor = executor;
        this.sourceStorage = sourceStorage;
    }

    public ImportState stateOf(String courseId) {
        ImportState inMemory = states.get(courseId);
        if (inMemory != null) {
            return inMemory;
        }
        ImportJobRow job = db.latestImportJob(courseId);
        if (job == null) {
            return new ImportState("IDLE", "", 0, 0, "IDLE");
        }
        return new ImportState(job.status(), job.error() == null ? "" : job.error(),
                job.total(), job.done(), job.phase());
    }

    // ---------------- 入口 ----------------

    public void importDirectoryAsync(String courseId, String path) {
        Path root = resolveImportPath(path);
        if (root == null || !Files.isDirectory(root)) {
            throw new IllegalArgumentException("目录不存在或不在允许的导入范围内: " + path);
        }
        start(courseId, jobId -> doImportDir(courseId, root, jobId));
    }

    public void importZipAsync(String courseId, MultipartFile zip) throws Exception {
        Path tmpDir = Path.of(props.dataDir(), "tmp", "zip-" + Json.id());
        Files.createDirectories(tmpDir);
        Path zipFile = tmpDir.resolve("upload.zip");
        try (InputStream in = zip.getInputStream()) {
            Files.copy(in, zipFile, StandardCopyOption.REPLACE_EXISTING);
        }
        start(courseId, jobId -> {
            Path out = tmpDir.resolve("files");
            try {
                unzip(zipFile, out);
                doImportDir(courseId, out, jobId);
            } finally {
                deleteQuietly(tmpDir);
            }
        });
    }

    private void start(String courseId, Job job) {
        beginImport(courseId);
        String jobId = Json.id();
        long now = System.currentTimeMillis();
        try {
            db.insertImportJob(new ImportJobRow(jobId, courseId, "DISCOVERING", "RUNNING",
                    0, 0, 0, now, 0, null));
        } catch (RuntimeException e) {
            states.remove(courseId);
            throw e;
        }
        submit(courseId, jobId, job);
    }

    /**
     * 分片合并后的复用入口：同步完成 zip 安全检查与解压，再在同一事务中
     * 创建 import_job 并把 upload_session 置 COMPLETED；解析仍在导入线程执行。
     * 非法 zip/zip slip/条目数超限抛 {@link ZipRejectedException}，解压体积超限同；
     * 解压失败时不创建导入任务，会话由调用方回退为可重试状态。
     */
    public String importMergedZip(String courseId, String uploadSessionId, Path mergedZip,
                                  Path workDir, String archiveSha256) {
        Path out = workDir.resolve("files");
        try {
            unzip(mergedZip, out);
        } catch (ZipRejectedException e) {
            deleteQuietly(workDir);
            throw e;
        } catch (Exception e) {
            deleteQuietly(workDir);
            throw new ZipRejectedException("INVALID_ZIP", "压缩包无法解压: " + shortMsg(e));
        }

        beginImport(courseId);
        String jobId = Json.id();
        long now = System.currentTimeMillis();
        try {
            db.inTransaction(() -> {
                db.insertUploadImportJob(new ImportJobRow(jobId, courseId, "DISCOVERING",
                        "RUNNING", 0, 0, 0, now, 0, null), uploadSessionId);
                if (db.completeUploadSession(uploadSessionId, jobId, archiveSha256, now) != 1) {
                    throw new IllegalStateException("UPLOAD_SESSION_NOT_MERGING");
                }
            });
        } catch (RuntimeException e) {
            states.remove(courseId);
            deleteQuietly(workDir);
            throw e;
        }
        submit(courseId, jobId, jobIdValue -> {
            try {
                doImportDir(courseId, out, jobIdValue);
            } finally {
                deleteQuietly(workDir);
            }
        });
        return jobId;
    }

    /** 本进程是否有该课程的导入执行体；数据库 RUNNING 残留不视为活动导入。 */
    public boolean isActivelyImporting(String courseId) {
        ImportState current = states.get(courseId);
        return current != null && "RUNNING".equals(current.status());
    }

    /** 同一课程同时只允许一个导入执行体；与索引/重试准入一起构成内容变更互斥。 */
    private synchronized void beginImport(String courseId) {
        synchronized (db) {
            if (db.getCourse(courseId) == null) throw ApiException.notFound("课程不存在");
            ImportState current = states.get(courseId);
            if (current != null && "RUNNING".equals(current.status())) {
                throw ApiException.conflict("COURSE_CONTENT_CHANGING", "课程资料正在导入，请稍后再试");
            }
            states.put(courseId, new ImportState("RUNNING", "正在扫描资料…", 0, 0, "DISCOVERING"));
        }
    }

    private void submit(String courseId, String jobId, Job job) {
        executor.submit(() -> {
            try {
                job.run(jobId);
                ImportState s = states.get(courseId);
                int total = s == null ? 0 : s.total();
                int done = s == null ? 0 : s.done();
                states.put(courseId, new ImportState("DONE",
                        "导入完成，共处理 " + done + " 个文件", total, done, "DONE"));
                db.updateImportJob(jobId, "DONE", "DONE", total, done, 0, null, true);
            } catch (Exception e) {
                log.warn("导入失败 course={} job={}", courseId, jobId, e);
                String message = shortMsg(e);
                states.put(courseId, new ImportState("FAILED", "导入失败: " + message, 0, 0, "FAILED"));
                db.updateImportJob(jobId, "FAILED", "FAILED", 0, 0, 0, message, true);
            }
        });
    }

    // ---------------- 目录处理 ----------------

    private void doImportDir(String courseId, Path root, String jobId) throws Exception {
        List<Path> files;
        try (var stream = Files.walk(root, 12)) {
            files = stream.filter(Files::isRegularFile)
                    .filter(p -> !isIgnored(p))
                    .sorted(Comparator.comparing(p -> root.relativize(p).toString()))
                    .toList();
        }
        updateState(courseId, "RUNNING", "发现 " + files.size() + " 个文件", files.size(), 0, "EXTRACTING");
        db.updateImportJob(jobId, "EXTRACTING", "RUNNING", files.size(), 0, 0, null, false);

        int done = 0;
        int failed = 0;
        int skipRows = 0;
        updateState(courseId, "RUNNING", "正在清洗与分块…", files.size(), 0, "CLEANING");
        for (Path file : files) {
            String relPath = root.relativize(file).toString().replace('\\', '/');
            String ext = TextExtractor.extension(file.toFile());
            String outcome;
            if (!TextExtractor.supported(ext)) {
                outcome = "SKIPPED";
                if (skipRows++ < MAX_SKIP_ROWS) {
                    insertSkipped(courseId, jobId, relPath, ext,
                            "不在白名单（仅支持 pdf/ppt/pptx/doc/docx）");
                }
            } else {
                try {
                    outcome = processOne(courseId, jobId, relPath, ext, file);
                } catch (Exception e) {
                    log.warn("解析失败 {}: {}", relPath, e.toString());
                    insertFailed(courseId, jobId, relPath, ext, "解析失败: " + shortMsg(e), file);
                    outcome = "ERROR";
                    failed++;
                }
            }
            db.insertTaskEvent(jobId, "INGEST", outcome, relPath, 0);
            done++;
            if (done % 5 == 0 || done == files.size()) {
                updateState(courseId, "RUNNING", "已处理 " + done + " / " + files.size(),
                        files.size(), done, "CLEANING");
                db.updateImportJob(jobId, "CLEANING", "RUNNING", files.size(), done, failed, null, false);
            }
        }
        updateState(courseId, "RUNNING", "分块完成，共 " + done + " 个文件",
                files.size(), done, "CHUNKING");
        db.updateImportJob(jobId, "CHUNKING", "RUNNING", files.size(), done, failed, null, false);
    }

    private void updateState(String courseId, String status, String message, int total, int done,
                             String phase) {
        states.put(courseId, new ImportState(status, message, total, done, phase));
    }

    public static boolean hasLowTextPageRatio(String ext, int pageCount, int lowTextPages) {
        String normalized = ext == null ? "" : ext.toLowerCase(java.util.Locale.ROOT);
        boolean paginated = "pdf".equals(normalized) || "ppt".equals(normalized)
                || "pptx".equals(normalized);
        return paginated && pageCount >= 10 && lowTextPages >= pageCount * 0.8;
    }

    private String processOne(String courseId, String jobId, String relPath, String ext, Path file)
            throws Exception {
        long size = Files.size(file);
        if (size > MAX_FILE_BYTES) {
            insertSkipped(courseId, jobId, relPath, ext, "文件超过 100MB 限制");
            return "SKIPPED";
        }
        String sha = sha256(file);
        if (db.existsOkSha(courseId, sha)) {
            insertSkipped(courseId, jobId, relPath, ext, "重复文件（哈希相同且已成功解析）");
            return "SKIPPED";
        }

        String docId = Json.id();
        String role = detectRole(relPath);
        List<TextExtractor.PageText> pages = TextExtractor.extract(file, ext);
        Cleaner.Result cleaned = Cleaner.clean(pages);
        String status = "OK";
        String skipReason = "";
        if (cleaned.cleanChars() == 0) {
            status = "LOW_TEXT";
            skipReason = "未提取到有效文本（疑似扫描版/纯图片，需 OCR）";
        } else if (hasLowTextPageRatio(ext, pages.size(), cleaned.lowTextPages())) {
            status = "LOW_TEXT";
            skipReason = "超过 80% 的页无法提取文字（疑似扫描版，需 OCR）";
        } else if (cleaned.duplicatePages() > 0) {
            skipReason = "已去除 " + cleaned.duplicatePages() + " 个近似重复页";
        }

        int rawChars = cleaned.rawChars();
        int cleanChars = cleaned.cleanChars();
        int estTokens = Json.estimateTokens(cleanChars);
        String headingPath = relPath.replaceAll("\\.[^.]+$", "");
        String locKind = locKind(ext);
        List<Chunker.Draft> drafts = "LOW_TEXT".equals(status)
                ? List.of()
                : Chunker.chunk(cleaned.pages());
        String finalStatus = status;
        String finalSkipReason = skipReason;

        db.inTransaction(() -> {
            db.insertDocument(new DocumentRow(docId, courseId, relPath, ext, role,
                    pages.size(), rawChars, cleanChars, cleaned.lowTextPages(), finalSkipReason,
                    finalStatus, estTokens, cleaned.headerFooterLines(), cleaned.duplicatePages()),
                    sha);
            db.updateDocumentImportSource(docId, jobId, null);
            int seq = 0;
            for (Chunker.Draft draft : drafts) {
                db.insertChunk(new ChunkRow(Json.id(), docId, courseId, seq++,
                        draft.locStart(), draft.locEnd(), locKind, headingPath, draft.text(),
                        draft.estTokens(), draft.summary(), draft.priority()));
            }
        });
        return "OK";
    }

    // ---------------- 写入辅助 ----------------

    private void insertSkipped(String courseId, String jobId, String relPath, String ext,
                               String reason) {
        String docId = Json.id();
        db.inTransaction(() -> {
            db.insertDocument(new DocumentRow(docId, courseId, relPath, ext,
                    "OTHER", 0, 0, 0, 0, reason, "SKIPPED", 0, 0, 0), "skip-" + relPath);
            db.updateDocumentImportSource(docId, jobId, null);
        });
    }

    /** 仅 ERROR 文件保留原始字节；先安全落盘再登记，复制失败不伪造可重试。 */
    private void insertFailed(String courseId, String jobId, String relPath, String ext,
                              String reason, Path sourceFile) {
        String docId = Json.id();
        String sourceKey = retainErrorSource(jobId, docId, relPath, sourceFile);
        db.inTransaction(() -> {
            db.insertDocument(new DocumentRow(docId, courseId, relPath, ext,
                    detectRole(relPath), 0, 0, 0, 0, reason, "ERROR", 0, 0, 0),
                    "err-" + relPath + "-" + System.nanoTime());
            db.updateDocumentImportSource(docId, jobId, sourceKey);
        });
    }

    private String retainErrorSource(String jobId, String docId, String relPath, Path sourceFile) {
        if (sourceStorage == null) {
            return null;
        }
        try {
            return sourceStorage.store(jobId, docId, sourceFile);
        } catch (Exception e) {
            log.warn("失败文件来源留存失败 {}: {}", relPath, e.toString());
            return null;
        }
    }

    static String locKind(String ext) {
        return switch (ext == null ? "" : ext.toLowerCase(Locale.ROOT)) {
            case "ppt", "pptx" -> "SLIDE";
            case "pdf" -> "PAGE";
            case "doc", "docx" -> "PARAGRAPH";
            default -> "PAGE";
        };
    }

    private static String detectRole(String relPath) {
        String lower = relPath.toLowerCase(Locale.ROOT);
        if (lower.contains("真题") || lower.contains("exam") || lower.contains("试题")
                || lower.contains("试卷") || lower.contains("考题") || lower.contains("题库")
                || lower.contains("期末") || lower.contains("期中")) {
            return "EXAM";
        }
        if (lower.contains("作业") || lower.contains("homework") || lower.contains("习题")
                || lower.contains("练习") || lower.contains("答案") || lower.contains("practice")) {
            return "HOMEWORK";
        }
        return "LECTURE";
    }

    private static boolean isIgnored(Path p) {
        String name = p.getFileName().toString();
        return name.startsWith(".") || name.startsWith("~$")
                || name.equalsIgnoreCase("Thumbs.db")
                || name.equalsIgnoreCase("desktop.ini");
    }

    // ---------------- ZIP ----------------

    /** ZipInputStream 对非 zip 数据会静默返回空归档，先显式校验 zip 文件头。 */
    private static void requireZipSignature(Path zipFile) throws Exception {
        byte[] head = new byte[4];
        int read;
        try (InputStream in = Files.newInputStream(zipFile)) {
            read = in.readNBytes(head, 0, head.length);
        }
        if (read < 4 || head[0] != 'P' || head[1] != 'K') {
            throw new ZipRejectedException("INVALID_ZIP", "压缩包损坏或不是有效 zip");
        }
        int third = head[2] & 0xff;
        int fourth = head[3] & 0xff;
        boolean valid = (third == 3 && fourth == 4)
                || (third == 5 && fourth == 6)
                || (third == 7 && fourth == 8);
        if (!valid) {
            throw new ZipRejectedException("INVALID_ZIP", "压缩包损坏或不是有效 zip");
        }
    }

    private void unzip(Path zipFile, Path out) throws Exception {
        requireZipSignature(zipFile);
        Path base = out.toAbsolutePath().normalize();
        Files.createDirectories(base);
        long totalBytes = 0;
        int entries = 0;
        try (ZipInputStream zin = new ZipInputStream(Files.newInputStream(zipFile))) {
            ZipEntry entry;
            while ((entry = zin.getNextEntry()) != null) {
                if (++entries > 4000) {
                    throw new ZipRejectedException("ZIP_TOO_MANY_ENTRIES",
                            "压缩包条目过多（>4000）");
                }
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName().replace('\\', '/');
                // 先拒绝路径穿越，再做隐藏文件跳过；否则 "../x" 会被当成隐藏文件放过。
                if (name.startsWith("/") || name.equals("..") || name.startsWith("../")
                        || name.contains("/../")) {
                    throw new ZipRejectedException("INVALID_ZIP",
                            "压缩包包含非法路径: " + name);
                }
                if (name.startsWith("__MACOSX/") || name.contains("/.") || name.startsWith(".")) {
                    continue;
                }
                Path target = base.resolve(name).normalize();
                if (!target.startsWith(base)) {
                    throw new ZipRejectedException("INVALID_ZIP",
                            "压缩包包含非法路径: " + name);
                }
                Files.createDirectories(target.getParent());
                long written = Files.copy(zin, target, StandardCopyOption.REPLACE_EXISTING);
                totalBytes += written;
                if (totalBytes > MAX_ZIP_BYTES) {
                    throw new ZipRejectedException("ZIP_TOO_LARGE", "解压后超过 800MB 限制");
                }
            }
        } catch (java.util.zip.ZipException e) {
            throw new ZipRejectedException("INVALID_ZIP", "压缩包损坏或不是有效 zip");
        }
    }

    // ---------------- 路径与工具 ----------------

    /** 允许导入的服务器目录根：配置项逗号分隔，解析为绝对路径 */
    public List<Path> importRoots() {
        List<Path> roots = new ArrayList<>();
        String raw = props.importRoots() == null ? "" : props.importRoots();
        for (String part : raw.split(",")) {
            if (part.isBlank()) {
                continue;
            }
            try {
                roots.add(Path.of(part.strip()).toAbsolutePath().normalize());
            } catch (Exception ignored) {
                // 非法路径直接跳过
            }
        }
        return roots;
    }

    private Path resolveImportPath(String path) {
        try {
            Path candidate = Path.of(path).toAbsolutePath().normalize();
            for (Path root : importRoots()) {
                if (candidate.startsWith(root)) {
                    return candidate;
                }
            }
        } catch (Exception ignored) {
            return null;
        }
        return null;
    }

    private static String sha256(Path file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static String shortMsg(Exception e) {
        String m = e.getMessage();
        if (m == null) {
            return e.getClass().getSimpleName();
        }
        return m.length() > 120 ? m.substring(0, 120) : m;
    }

    private static void deleteQuietly(Path dir) {
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                    // 清理失败不影响结果
                }
            });
        } catch (Exception ignored) {
            // 同上
        }
    }

    @FunctionalInterface
    private interface Job {
        void run(String jobId) throws Exception;
    }
}
