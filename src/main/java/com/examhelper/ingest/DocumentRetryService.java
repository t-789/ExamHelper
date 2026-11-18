package com.examhelper.ingest;

import com.examhelper.model.DomainEnums.DocumentRetryStatus;
import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.DocumentRetryRow;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.DocumentStorageInfo;
import com.examhelper.store.Db;
import com.examhelper.util.Json;
import com.examhelper.web.ApiException;
import com.examhelper.web.dto.DocumentRetryResponse;
import com.examhelper.web.dto.DocumentView;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/**
 * 单文件失败重试：严格所有者、Idempotency-Key 幂等、单文档原子替换。
 * 重试复用导入的抽取→清洗→分块链路，不绕过白名单；其他文档的片段、索引与状态不受影响。
 */
@Service
public class DocumentRetryService {

    private static final Logger log = LoggerFactory.getLogger(DocumentRetryService.class);
    private static final int MAX_KEY_LENGTH = 128;

    private final Db db;
    private final ImportSourceStorage sourceStorage;
    private final CourseContentGuard guard;
    private final ExecutorService executor;
    private final Map<String, Object> courseLocks = new ConcurrentHashMap<>();

    public DocumentRetryService(Db db, ImportSourceStorage sourceStorage, CourseContentGuard guard,
                                @Qualifier("ingestExecutor") ExecutorService executor) {
        this.db = db;
        this.sourceStorage = sourceStorage;
        this.guard = guard;
        this.executor = executor;
    }

    /** 受理重试；同一 (documentId, requestKey) 的重复请求直接返回同一次处理结果。 */
    public DocumentRetryResponse retry(String courseId, String documentId, String rawKey) {
        String requestKey = normalizeKey(rawKey);
        synchronized (courseLock(courseId)) {
            DocumentRow doc = db.getDocument(documentId);
            if (doc == null || !courseId.equals(doc.courseId())) {
                throw ApiException.notFound("资料不存在");
            }
            DocumentRetryRow existing = db.findDocumentRetry(documentId, requestKey);
            if (existing != null) {
                return response(existing, true);
            }

            guard.assertStable(courseId);
            DocumentStorageInfo info = db.documentStorageInfo(documentId);
            if (!"ERROR".equalsIgnoreCase(doc.status())) {
                throw new ApiException(409, "DOCUMENT_NOT_RETRYABLE", "当前资料不处于可重试的失败状态");
            }
            if (info == null || info.retrySourceKey() == null
                    || !sourceStorage.exists(info.retrySourceKey())) {
                throw new ApiException(409, "RETRY_SOURCE_MISSING",
                        DocumentView.SOURCE_MISSING_HINT);
            }

            String retryId = Json.id();
            long now = System.currentTimeMillis();
            DocumentRetryRow accepted = new DocumentRetryRow(retryId, documentId, requestKey,
                    DocumentRetryStatus.RETRYING.name(), null, now, now, null);
            try {
                db.inTransaction(() -> {
                    if (db.getCourse(courseId) == null) throw ApiException.notFound("课程不存在");
                    if (db.markDocumentProcessingForRetry(documentId) != 1) {
                        throw new ApiException(409, "DOCUMENT_NOT_RETRYABLE",
                                "当前资料不处于可重试的失败状态");
                    }
                    db.insertDocumentRetry(accepted);
                });
            } catch (RuntimeException e) {
                DocumentRetryRow raced = db.findDocumentRetry(documentId, requestKey);
                if (raced != null) {
                    return response(raced, true);
                }
                throw e;
            }

            DocumentView view = view(db.getDocument(documentId), accepted);
            try {
                executor.submit(() -> process(retryId, courseId, documentId));
            } catch (RuntimeException e) {
                log.error("document retry submit failed course={} documentId={} retryId={} reason={}",
                        courseId, documentId, retryId, e.toString());
                finishError(retryId, documentId, "重试任务提交失败，请稍后重试");
                throw new ApiException(503, "RETRY_SUBMIT_FAILED", "重试任务提交失败，请稍后重试");
            }
            log.info("document retry accepted course={} documentId={} retryId={} retryCount={}",
                    courseId, documentId, retryId, info.retryCount() + 1);
            return new DocumentRetryResponse(retryId, DocumentRetryStatus.RETRYING, view, false);
        }
    }

    /** 单文档视图：包含真实来源文件存在性与最近一次重试状态。 */
    public DocumentView view(String documentId) {
        DocumentRow doc = documentId == null ? null : db.getDocument(documentId);
        return doc == null ? null : view(doc);
    }

    public DocumentView view(DocumentRow doc) {
        return view(doc, null);
    }

    private DocumentView view(DocumentRow doc, DocumentRetryRow known) {
        if (doc == null) {
            return null;
        }
        DocumentStorageInfo info = db.documentStorageInfo(doc.id());
        DocumentRetryRow latest = known == null ? db.latestDocumentRetry(doc.id()) : known;
        boolean present = info != null && sourceStorage.exists(info.retrySourceKey());
        return DocumentView.from(doc, info, latest, present);
    }

    private DocumentRetryResponse response(DocumentRetryRow retry, boolean duplicate) {
        DocumentRow doc = db.getDocument(retry.documentId());
        DocumentView view = view(doc);
        return new DocumentRetryResponse(retry.retryId(), statusOf(retry.status()), view, duplicate);
    }

    // ---------------- 重试处理 ----------------

    private void process(String retryId, String courseId, String documentId) {
        try {
            DocumentRow doc = db.getDocument(documentId);
            DocumentStorageInfo info = db.documentStorageInfo(documentId);
            if (doc == null || info == null || info.retrySourceKey() == null) {
                finishError(retryId, documentId, DocumentView.SOURCE_MISSING_HINT);
                return;
            }
            String sourceKey = info.retrySourceKey();
            Path source;
            try {
                source = sourceStorage.resolve(sourceKey);
            } catch (RuntimeException e) {
                finishError(retryId, documentId, DocumentView.SOURCE_MISSING_HINT);
                return;
            }
            if (!Files.isRegularFile(source)) {
                finishError(retryId, documentId, DocumentView.SOURCE_MISSING_HINT);
                return;
            }

            String ext = doc.ext();
            if (!TextExtractor.supported(ext)) {
                throw new IOException("不支持的文件类型: " + ext);
            }
            List<TextExtractor.PageText> pages = TextExtractor.extract(source, ext);
            Cleaner.Result cleaned = Cleaner.clean(pages);
            int rawChars = cleaned.rawChars();
            int cleanChars = cleaned.cleanChars();
            int estTokens = Json.estimateTokens(cleanChars);
            String sha = sha256(source);
            String headingPath = doc.relPath().replaceAll("\\.[^.]+$", "");
            String locKind = IngestService.locKind(ext);

            if (cleanChars == 0) {
                finishLowText(retryId, documentId, sourceKey, pages.size(), rawChars, cleanChars,
                        cleaned, estTokens, sha, "未提取到有效文本（疑似扫描版/纯图片，需 OCR）");
                return;
            }
            if (IngestService.hasLowTextPageRatio(ext, pages.size(), cleaned.lowTextPages())) {
                finishLowText(retryId, documentId, sourceKey, pages.size(), rawChars, cleanChars,
                        cleaned, estTokens, sha,
                        "超过 80% 的页无法提取文字（疑似扫描版，需 OCR）");
                return;
            }

            String reason = cleaned.duplicatePages() > 0
                    ? "已去除 " + cleaned.duplicatePages() + " 个近似重复页" : "";
            List<ChunkRow> newChunks = new ArrayList<>();
            int seq = 0;
            for (Chunker.Draft draft : Chunker.chunk(cleaned.pages())) {
                newChunks.add(new ChunkRow(Json.id(), documentId, courseId, seq++,
                        draft.locStart(), draft.locEnd(), locKind, headingPath, draft.text(),
                        draft.estTokens(), draft.summary(), draft.priority()));
            }
            db.inTransaction(() -> {
                db.updateDocumentParsed(documentId, pages.size(), rawChars, cleanChars,
                        cleaned.lowTextPages(), "OK", reason, estTokens,
                        cleaned.headerFooterLines(), cleaned.duplicatePages(), sha);
                db.deleteChunksOfDocument(documentId);
                for (ChunkRow chunk : newChunks) {
                    db.insertChunk(chunk);
                }
                db.clearDocumentRetrySource(documentId);
                db.finishDocumentRetry(retryId, DocumentRetryStatus.OK.name(), null,
                        System.currentTimeMillis());
            });
            sourceStorage.delete(sourceKey);
            log.info("document retry finished course={} documentId={} retryId={} status=OK "
                            + "chunks={} sourceCleared=1",
                    courseId, documentId, retryId, newChunks.size());
        } catch (Exception e) {
            String reason = "解析失败: " + shortMsg(e);
            finishError(retryId, documentId, reason);
            log.info("document retry finished course={} documentId={} retryId={} status=ERROR "
                            + "reason={}",
                    courseId, documentId, retryId, reason);
        }
    }

    private void finishLowText(String retryId, String documentId, String sourceKey, int pageCount,
                               int rawChars, int cleanChars, Cleaner.Result cleaned,
                               int estTokens, String sha, String reason) {
        db.inTransaction(() -> {
            db.updateDocumentParsed(documentId, pageCount, rawChars, cleanChars,
                    cleaned.lowTextPages(), "LOW_TEXT", reason, estTokens,
                    cleaned.headerFooterLines(), cleaned.duplicatePages(), sha);
            db.deleteChunksOfDocument(documentId);
            db.clearDocumentRetrySource(documentId);
            db.finishDocumentRetry(retryId, DocumentRetryStatus.LOW_TEXT.name(), null,
                    System.currentTimeMillis());
        });
        sourceStorage.delete(sourceKey);
        log.info("document retry finished documentId={} retryId={} status=LOW_TEXT sourceCleared=1",
                documentId, retryId);
    }

    /** 失败收尾是独立短事务：成功事务已回滚，不留下半批片段；来源与计数保留。 */
    private void finishError(String retryId, String documentId, String reason) {
        try {
            db.inTransaction(() -> {
                db.markDocumentRetryFailure(documentId, reason);
                db.finishDocumentRetry(retryId, DocumentRetryStatus.ERROR.name(), reason,
                        System.currentTimeMillis());
            });
        } catch (RuntimeException e) {
            log.error("document retry finalize failed documentId={} retryId={} reason={}",
                    documentId, retryId, e.toString());
        }
    }

    // ---------------- 内部工具 ----------------

    private Object courseLock(String courseId) {
        return courseLocks.computeIfAbsent(courseId == null ? "" : courseId, key -> new Object());
    }

    private static String normalizeKey(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            throw new ApiException(400, "INVALID_IDEMPOTENCY_KEY", "缺少 Idempotency-Key 请求头");
        }
        String key = rawKey.strip();
        if (key.length() > MAX_KEY_LENGTH
                || key.chars().anyMatch(c -> c < 0x21 || c > 0x7e)) {
            throw new ApiException(400, "INVALID_IDEMPOTENCY_KEY",
                    "Idempotency-Key 必须是 1～128 个可见 ASCII 字符");
        }
        return key;
    }

    private static DocumentRetryStatus statusOf(String status) {
        try {
            return DocumentRetryStatus.valueOf(status);
        } catch (RuntimeException e) {
            return DocumentRetryStatus.ERROR;
        }
    }

    private static String sha256(Path file) throws IOException {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static String shortMsg(Throwable e) {
        String message = e.getMessage();
        if (message == null) {
            return e.getClass().getSimpleName();
        }
        String single = message.replace('\n', ' ').replace('\r', ' ');
        return single.length() > 120 ? single.substring(0, 120) : single;
    }
}
