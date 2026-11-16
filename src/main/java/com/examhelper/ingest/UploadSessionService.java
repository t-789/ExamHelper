package com.examhelper.ingest;

import com.examhelper.config.UploadProperties;
import com.examhelper.model.DomainEnums.UploadSessionStatus;
import com.examhelper.model.Models.UploadChunkRow;
import com.examhelper.model.Models.UploadSessionRow;
import com.examhelper.store.Db;
import com.examhelper.util.Json;
import com.examhelper.web.ApiException;
import com.examhelper.web.dto.ChunkAckResponse;
import com.examhelper.web.dto.CompleteUploadResponse;
import com.examhelper.web.dto.CreateUploadSessionRequest;
import com.examhelper.web.dto.UploadSessionResponse;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 同一 zip 的分片上传会话：创建幂等、分片确认、合并与唯一导入、过期与重启恢复。
 * uploadId 由服务端生成，只用于定位会话与文件目录，不作为绕过鉴权的凭证；
 * 原始文件名只存数据库，绝不拼进文件系统路径。
 */
@Service
public class UploadSessionService implements UploadRecoveryHook {

    private static final Logger log = LoggerFactory.getLogger(UploadSessionService.class);

    static final long MAX_ARCHIVE_BYTES = 200L * 1024 * 1024;
    static final long MIN_CHUNK_BYTES = 1024L * 1024;
    static final long MAX_CHUNK_BYTES = 16L * 1024 * 1024;
    private static final int MAX_TOTAL_CHUNKS = 200;
    private static final int MAX_FILE_NAME_LENGTH = 255;
    private static final Pattern SHA256_HEX = Pattern.compile("[0-9a-fA-F]{64}");

    private final Db db;
    private final UploadProperties uploadProps;
    private final UploadStorage storage;
    private final IngestService ingest;
    private final CourseContentGuard guard;

    public UploadSessionService(Db db, UploadProperties uploadProps, UploadStorage storage,
                                IngestService ingest, CourseContentGuard guard) {
        this.db = db;
        this.uploadProps = uploadProps;
        this.storage = storage;
        this.ingest = ingest;
        this.guard = guard;
    }

    // ---------------- 会话创建与查询 ----------------

    public UploadSessionResponse create(String courseId, String ownerId,
                                        CreateUploadSessionRequest request) {
        validateCreate(request);
        String fileName = request.fileName();
        long now = System.currentTimeMillis();
        long ttlMillis = ttlMillis();

        UploadSessionRow existing = db.findUploadSession(courseId, ownerId,
                request.clientToken().toString());
        if (existing != null) {
            return repeatCreate(existing, request);
        }

        UploadSessionRow row = new UploadSessionRow(Json.id(), courseId, ownerId,
                request.clientToken().toString(), fileName, request.fileSize(),
                request.lastModified(), request.chunkSize(), request.totalChunks(), 0,
                UploadSessionStatus.UPLOADING.name(), null, null, null, now, now,
                now + ttlMillis, null);
        try {
            db.insertUploadSession(row);
        } catch (RuntimeException e) {
            if (!isUniqueViolation(e)) {
                throw e;
            }
            UploadSessionRow raced = db.findUploadSession(courseId, ownerId,
                    request.clientToken().toString());
            if (raced == null) {
                throw e;
            }
            return repeatCreate(raced, request);
        }
        log.info("upload session created course={} uploadId={} fileName={} size={} chunks={}",
                courseId, row.uploadId(), fileName, request.fileSize(), request.totalChunks());
        return toResponse(row, false);
    }

    public List<UploadSessionResponse> listActive(String courseId, String ownerId) {
        return db.listActiveUploadSessions(courseId, ownerId).stream()
                .map(row -> toResponse(row, false))
                .toList();
    }

    public UploadSessionResponse detail(String courseId, String ownerId, String uploadId) {
        UploadSessionRow row = requireSession(courseId, ownerId, uploadId);
        ensureNotExpired(row);
        return toResponse(row, true);
    }

    private UploadSessionResponse repeatCreate(UploadSessionRow existing,
                                               CreateUploadSessionRequest request) {
        if (!sameMetadata(existing, request)) {
            throw new ApiException(409, "UPLOAD_SESSION_CONFLICT",
                    "相同 clientToken 对应不同的上传文件元数据");
        }
        ensureNotExpired(existing);
        return toResponse(existing, true);
    }

    private static boolean sameMetadata(UploadSessionRow row, CreateUploadSessionRequest request) {
        long lastModified = row.lastModified() == null ? 0L : row.lastModified();
        return row.fileName().equals(request.fileName())
                && row.fileSize() == request.fileSize()
                && lastModified == request.lastModified()
                && row.chunkSize() == request.chunkSize()
                && row.totalChunks() == request.totalChunks();
    }

    private void validateCreate(CreateUploadSessionRequest request) {
        if (request == null) {
            throw badRequest("INVALID_UPLOAD_SESSION", "缺少上传会话参数");
        }
        if (request.clientToken() == null) {
            throw badRequest("INVALID_UPLOAD_SESSION", "clientToken 必须是合法 UUID");
        }
        String name = request.fileName();
        if (name == null || name.isBlank() || name.length() > MAX_FILE_NAME_LENGTH) {
            throw badRequest("INVALID_UPLOAD_SESSION", "文件名不能为空且不能超过 255 个字符");
        }
        if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0
                || name.chars().anyMatch(Character::isISOControl)) {
            throw badRequest("INVALID_UPLOAD_SESSION", "文件名包含非法字符");
        }
        if (!name.toLowerCase(Locale.ROOT).endsWith(".zip")) {
            throw badRequest("INVALID_UPLOAD_SESSION", "仅支持 .zip 压缩包");
        }
        if (request.fileSize() <= 0) {
            throw badRequest("INVALID_UPLOAD_SESSION", "文件大小必须大于 0");
        }
        if (request.fileSize() > MAX_ARCHIVE_BYTES) {
            throw new ApiException(413, "UPLOAD_TOO_LARGE", "单个压缩包不能超过 200MB");
        }
        if (request.lastModified() < 0) {
            throw badRequest("INVALID_UPLOAD_SESSION", "lastModified 不能为负数");
        }
        if (request.chunkSize() < MIN_CHUNK_BYTES || request.chunkSize() > MAX_CHUNK_BYTES) {
            throw badRequest("INVALID_UPLOAD_SESSION", "分片大小必须在 1～16 MiB 之间");
        }
        long expectedChunks = (request.fileSize() + request.chunkSize() - 1L) / request.chunkSize();
        if (expectedChunks < 1 || expectedChunks > MAX_TOTAL_CHUNKS
                || request.totalChunks() != expectedChunks) {
            throw badRequest("INVALID_UPLOAD_SESSION", "分片数与文件大小、分片大小不一致");
        }
    }

    // ---------------- 分片确认 ----------------

    public ChunkAckResponse receiveChunk(String courseId, String ownerId, String uploadId,
                                         int chunkIndex, InputStream body, long declaredLength,
                                         String clientSha256) throws IOException {
        synchronized (storage.lockOf(uploadId)) {
            UploadSessionRow session = requireSession(courseId, ownerId, uploadId);
            ensureNotExpired(session);
            if (!UploadSessionStatus.UPLOADING.name().equals(session.status())) {
                throw new ApiException(409, "UPLOAD_SESSION_CONFLICT",
                        "上传会话当前状态不允许继续写入分片");
            }
            if (chunkIndex < 0 || chunkIndex >= session.totalChunks()) {
                throw badRequest("INVALID_CHUNK_INDEX", "分片序号超出范围");
            }
            long expectedSize = expectedChunkSize(session, chunkIndex);
            String clientSha = normalizeClientSha(clientSha256);
            if (declaredLength > expectedSize) {
                throw new ApiException(413, "CHUNK_TOO_LARGE", "分片超过预期大小");
            }

            Path temp = storage.tempChunkFile(uploadId, chunkIndex);
            long size;
            String sha256;
            boolean tooLarge = false;
            try {
                Files.createDirectories(storage.chunkDir(uploadId));
                MessageDigest digest = sha256Digest();
                size = 0;
                try (FileOutputStream out = new FileOutputStream(temp.toFile())) {
                    byte[] buffer = new byte[1 << 16];
                    int n;
                    while ((n = body.read(buffer)) > 0) {
                        size += n;
                        if (size > expectedSize) {
                            tooLarge = true;
                            break;
                        }
                        digest.update(buffer, 0, n);
                        out.write(buffer, 0, n);
                    }
                    out.flush();
                    if (!tooLarge) {
                        out.getFD().sync();
                    }
                }
                sha256 = HexFormat.of().formatHex(digest.digest());
            } catch (IOException | RuntimeException e) {
                storage.deleteQuietly(temp);
                throw e;
            }

            if (tooLarge) {
                storage.deleteQuietly(temp);
                throw new ApiException(413, "CHUNK_TOO_LARGE", "分片超过预期大小");
            }
            if (size != expectedSize) {
                storage.deleteQuietly(temp);
                throw integrityError("分片实际大小与预期不符");
            }
            if (clientSha != null && !clientSha.equalsIgnoreCase(sha256)) {
                storage.deleteQuietly(temp);
                throw integrityError("分片哈希校验失败");
            }

            UploadChunkRow existing = db.getUploadChunk(uploadId, chunkIndex);
            if (existing != null) {
                if (!existing.sha256().equalsIgnoreCase(sha256)) {
                    storage.deleteQuietly(temp);
                    throw new ApiException(409, "CHUNK_CONFLICT",
                            "同一分片序号已存在不同内容，已拒绝覆盖");
                }
                if (!storage.chunkIntact(uploadId, chunkIndex, expectedSize, sha256)) {
                    storage.moveAtomically(temp, storage.chunkFile(uploadId, chunkIndex));
                } else {
                    storage.deleteQuietly(temp);
                }
                touchSession(session);
                log.info("upload chunk duplicate course={} uploadId={} chunk={}",
                        courseId, uploadId, chunkIndex);
                return new ChunkAckResponse(uploadId, chunkIndex, size, sha256,
                        db.countUploadChunks(uploadId), session.totalChunks(), true);
            }

            try {
                storage.moveAtomically(temp, storage.chunkFile(uploadId, chunkIndex));
            } catch (IOException e) {
                storage.deleteQuietly(temp);
                throw new IllegalStateException("分片落盘失败", e);
            }

            Db.ChunkConfirmResult result;
            try {
                result = db.confirmUploadChunk(new UploadChunkRow(uploadId, chunkIndex, size,
                                sha256, storage.storageKey(uploadId, chunkIndex),
                                System.currentTimeMillis()),
                        System.currentTimeMillis() + ttlMillis(), System.currentTimeMillis());
            } catch (IllegalStateException e) {
                if ("UPLOAD_SESSION_NOT_UPLOADING".equals(e.getMessage())) {
                    throw afterStateChanged(session);
                }
                throw new ApiException(503, "UPLOAD_STATE_UNAVAILABLE",
                        "分片已接收但登记失败，请稍后重试");
            }
            if (result.conflict()) {
                throw new ApiException(409, "CHUNK_CONFLICT",
                        "同一分片序号已存在不同内容，已拒绝覆盖");
            }
            log.info("upload chunk confirmed course={} uploadId={} chunk={} size={} received={}/{}",
                    courseId, uploadId, chunkIndex, size, result.receivedChunks(),
                    session.totalChunks());
            return new ChunkAckResponse(uploadId, chunkIndex, size, sha256,
                    result.receivedChunks(), session.totalChunks(), result.duplicate());
        }
    }

    private void touchSession(UploadSessionRow session) {
        long now = System.currentTimeMillis();
        db.touchUploadSession(session.uploadId(), now, now + ttlMillis());
    }

    private ApiException afterStateChanged(UploadSessionRow session) {
        UploadSessionRow latest = db.getUploadSession(session.uploadId());
        if (latest == null) {
            return ApiException.notFound("上传会话不存在");
        }
        if (UploadSessionStatus.EXPIRED.name().equals(latest.status())
                || latest.expiresAt() <= System.currentTimeMillis()) {
            return expired();
        }
        return new ApiException(409, "UPLOAD_SESSION_CONFLICT",
                "上传会话当前状态不允许继续写入分片");
    }

    // ---------------- 合并与唯一导入 ----------------

    public CompleteUploadResponse complete(String courseId, String ownerId, String uploadId) {
        synchronized (storage.lockOf(uploadId)) {
            UploadSessionRow session = requireSession(courseId, ownerId, uploadId);
            ensureNotExpired(session);
            if (UploadSessionStatus.COMPLETED.name().equals(session.status())) {
                return new CompleteUploadResponse(uploadId, UploadSessionStatus.COMPLETED,
                        session.importJobId(), session.archiveSha256(), true);
            }
            if (UploadSessionStatus.MERGING.name().equals(session.status())) {
                return new CompleteUploadResponse(uploadId, UploadSessionStatus.MERGING,
                        session.importJobId(), session.archiveSha256(), true);
            }
            if (!UploadSessionStatus.UPLOADING.name().equals(session.status())) {
                throw new ApiException(409, "UPLOAD_SESSION_CONFLICT",
                        "上传会话当前状态不允许完成");
            }
            requireAllChunks(session);
            guard.assertStable(courseId);

            long now = System.currentTimeMillis();
            if (db.markUploadMerging(uploadId, now) != 1) {
                UploadSessionRow latest = db.getUploadSession(uploadId);
                if (latest != null && UploadSessionStatus.COMPLETED.name().equals(latest.status())) {
                    return new CompleteUploadResponse(uploadId, UploadSessionStatus.COMPLETED,
                            latest.importJobId(), latest.archiveSha256(), true);
                }
                if (latest != null && UploadSessionStatus.MERGING.name().equals(latest.status())) {
                    return new CompleteUploadResponse(uploadId, UploadSessionStatus.MERGING,
                            latest.importJobId(), latest.archiveSha256(), true);
                }
                throw new ApiException(409, "UPLOAD_SESSION_CONFLICT",
                        "上传会话状态已变化，请刷新后重试");
            }

            String archiveSha256;
            try {
                archiveSha256 = reusableMerge(session) ? session.archiveSha256() : stitch(session);
                Path workDir = storage.workDir(uploadId);
                Files.createDirectories(workDir);
                String importJobId = ingest.importMergedZip(courseId, uploadId,
                        storage.mergedFile(uploadId), workDir, archiveSha256);
                db.deleteUploadChunks(uploadId);
                storage.deleteQuietly(storage.chunkDir(uploadId));
                storage.deleteQuietly(storage.mergedFile(uploadId));
                log.info("upload merged course={} uploadId={} importJobId={} archiveSha256={}",
                        courseId, uploadId, importJobId, archiveSha256);
                return new CompleteUploadResponse(uploadId, UploadSessionStatus.COMPLETED,
                        importJobId, archiveSha256, false);
            } catch (IngestService.ZipRejectedException e) {
                rollbackAfterFailure(uploadId, e.getMessage());
                storage.deleteQuietly(storage.mergedFile(uploadId));
                db.clearUploadArchiveSha(uploadId, System.currentTimeMillis());
                int status = "ZIP_TOO_LARGE".equals(e.code()) ? 413 : 400;
                throw new ApiException(status, e.code(), safeMessage(e.getMessage()));
            } catch (ApiException e) {
                if (rollbackAfterFailure(uploadId, e.getMessage()) != null) {
                    throw e;
                }
                return completedDuplicate(uploadId);
            } catch (IOException | RuntimeException e) {
                log.warn("upload merge failed course={} uploadId={} reason={}",
                        courseId, uploadId, e.toString());
                storage.deleteMergedTemps(uploadId);
                if (rollbackAfterFailure(uploadId, "合并失败，请重试") != null) {
                    throw new ApiException(503, "UPLOAD_MERGE_FAILED", "合并失败，请重试");
                }
                return completedDuplicate(uploadId);
            }
        }
    }

    private CompleteUploadResponse completedDuplicate(String uploadId) {
        UploadSessionRow latest = db.getUploadSession(uploadId);
        if (latest == null || !UploadSessionStatus.COMPLETED.name().equals(latest.status())) {
            throw new ApiException(503, "UPLOAD_MERGE_FAILED", "合并失败，请重试");
        }
        return new CompleteUploadResponse(uploadId, UploadSessionStatus.COMPLETED,
                latest.importJobId(), latest.archiveSha256(), false);
    }

    /** 合并/导入失败时把 MERGING 回退为 UPLOADING；返回 null 表示会话已被置 COMPLETED。 */
    private UploadSessionRow rollbackAfterFailure(String uploadId, String message) {
        long now = System.currentTimeMillis();
        db.revertUploadToUploading(uploadId, safeMessage(message), now + ttlMillis(), now);
        UploadSessionRow latest = db.getUploadSession(uploadId);
        if (latest != null && UploadSessionStatus.COMPLETED.name().equals(latest.status())) {
            return null;
        }
        return latest;
    }

    private void requireAllChunks(UploadSessionRow session) {
        int count = db.countUploadChunks(session.uploadId());
        if (count != session.totalChunks() || session.receivedChunks() != session.totalChunks()) {
            throw new ApiException(409, "UPLOAD_INCOMPLETE", "仍有分片未确认，无法完成上传");
        }
        for (int i = 0; i < session.totalChunks(); i++) {
            Path chunk = storage.chunkFile(session.uploadId(), i);
            try {
                if (!Files.isRegularFile(chunk)
                        || Files.size(chunk) != expectedChunkSize(session, i)) {
                    throw new ApiException(409, "UPLOAD_INCOMPLETE",
                            "分片文件缺失或大小不一致，请重新上传该分片");
                }
            } catch (IOException e) {
                throw new ApiException(409, "UPLOAD_INCOMPLETE",
                        "分片文件不可读取，请重新上传该分片");
            }
        }
    }

    private boolean reusableMerge(UploadSessionRow session) {
        if (session.archiveSha256() == null) {
            return false;
        }
        Path merged = storage.mergedFile(session.uploadId());
        try {
            if (!Files.isRegularFile(merged) || Files.size(merged) != session.fileSize()) {
                return false;
            }
            return session.archiveSha256().equalsIgnoreCase(storage.sha256(merged));
        } catch (IOException e) {
            return false;
        }
    }

    /** 按序号流式拼接并计算整包 SHA-256；先写临时文件，校验通过后原子重命名。 */
    private String stitch(UploadSessionRow session) throws IOException {
        Path merged = storage.mergedFile(session.uploadId());
        Path temp = storage.mergedTempFile(session.uploadId());
        MessageDigest digest = sha256Digest();
        long total = 0;
        try {
            try (FileOutputStream out = new FileOutputStream(temp.toFile())) {
                for (int i = 0; i < session.totalChunks(); i++) {
                    Path chunk = storage.chunkFile(session.uploadId(), i);
                    if (!Files.isRegularFile(chunk)
                            || Files.size(chunk) != expectedChunkSize(session, i)) {
                        throw new ApiException(409, "UPLOAD_INCOMPLETE",
                                "分片文件缺失或大小不一致，请重新上传该分片");
                    }
                    try (InputStream in = Files.newInputStream(chunk)) {
                        byte[] buffer = new byte[1 << 16];
                        int n;
                        while ((n = in.read(buffer)) > 0) {
                            total += n;
                            digest.update(buffer, 0, n);
                            out.write(buffer, 0, n);
                        }
                    }
                }
                out.flush();
                out.getFD().sync();
            }
            if (total != session.fileSize()) {
                throw new ApiException(409, "UPLOAD_INCOMPLETE", "合并大小与上传元数据不一致");
            }
            storage.moveAtomically(temp, merged);
        } catch (IOException | RuntimeException e) {
            storage.deleteQuietly(temp);
            throw e;
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    // ---------------- 启动恢复 ----------------

    /** 无 importJobId 的 MERGING 恢复为 UPLOADING；完整合并文件复核哈希后保留复用。 */
    @Override
    public void recoverMergingSessions() {
        long now = System.currentTimeMillis();
        for (UploadSessionRow row : db.listMergingUploadSessions()) {
            synchronized (storage.lockOf(row.uploadId())) {
                UploadSessionRow current = db.getUploadSession(row.uploadId());
                if (current == null || !UploadSessionStatus.MERGING.name().equals(current.status())) {
                    continue;
                }
                if (current.importJobId() != null) {
                    db.finalizeMergingWithJob(current.uploadId(), now);
                    log.info("upload recovery course={} uploadId={} fromStatus=MERGING "
                                    + "toStatus=COMPLETED importJobId={}",
                            current.courseId(), current.uploadId(), current.importJobId());
                    continue;
                }
                String archiveSha256 = verifiedMergeFile(current);
                storage.deleteMergedTemps(current.uploadId());
                int rows = db.resumeMergingUpload(current.uploadId(), archiveSha256,
                        now + ttlMillis(), now);
                if (rows == 1) {
                    log.info("upload recovery course={} uploadId={} fromStatus=MERGING "
                                    + "toStatus=UPLOADING mergeFileReusable={}",
                            current.courseId(), current.uploadId(), archiveSha256 != null);
                }
            }
        }
    }

    /** 完整合并文件才保留；已记录的整包哈希不匹配时删除，等待重新合并。 */
    private String verifiedMergeFile(UploadSessionRow session) {
        Path merged = storage.mergedFile(session.uploadId());
        try {
            if (!Files.isRegularFile(merged) || Files.size(merged) != session.fileSize()) {
                storage.deleteQuietly(merged);
                return null;
            }
            String sha = storage.sha256(merged);
            if (session.archiveSha256() != null
                    && !session.archiveSha256().equalsIgnoreCase(sha)) {
                storage.deleteQuietly(merged);
                return null;
            }
            return sha;
        } catch (IOException e) {
            storage.deleteQuietly(merged);
            return null;
        }
    }

    // ---------------- 内部工具 ----------------

    private UploadSessionRow requireSession(String courseId, String ownerId, String uploadId) {
        UploadSessionRow row = uploadId == null ? null : db.getUploadSession(uploadId);
        if (row == null || !row.courseId().equals(courseId) || !row.ownerId().equals(ownerId)) {
            throw ApiException.notFound("上传会话不存在或不可访问");
        }
        return row;
    }

    private void ensureNotExpired(UploadSessionRow row) {
        long now = System.currentTimeMillis();
        if (UploadSessionStatus.EXPIRED.name().equals(row.status())
                || (UploadSessionStatus.UPLOADING.name().equals(row.status())
                && row.expiresAt() <= now)) {
            throw expired();
        }
    }

    private UploadSessionResponse toResponse(UploadSessionRow row, boolean detail) {
        boolean active = UploadSessionStatus.UPLOADING.name().equals(row.status())
                || UploadSessionStatus.MERGING.name().equals(row.status());
        int received = active ? db.countUploadChunks(row.uploadId()) : row.receivedChunks();
        List<Integer> confirmed = detail && active
                ? db.listUploadChunks(row.uploadId()).stream()
                        .map(UploadChunkRow::chunkIndex).toList()
                : List.of();
        return new UploadSessionResponse(row.uploadId(),
                UploadSessionStatus.valueOf(row.status()), row.fileName(), row.fileSize(),
                row.lastModified() == null ? 0L : row.lastModified(), row.chunkSize(),
                row.totalChunks(), received, confirmed, row.expiresAt(), row.importJobId(),
                row.error());
    }

    static long expectedChunkSize(UploadSessionRow session, int chunkIndex) {
        if (chunkIndex == session.totalChunks() - 1) {
            return session.fileSize() - (long) session.chunkSize() * (session.totalChunks() - 1);
        }
        return session.chunkSize();
    }

    private long ttlMillis() {
        return uploadProps.sessionTtlHours() * 3600_000L;
    }

    private static String normalizeClientSha(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.strip();
        if (!SHA256_HEX.matcher(trimmed).matches()) {
            throw integrityError("X-Chunk-SHA256 必须是 64 位十六进制");
        }
        return trimmed;
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private static ApiException badRequest(String code, String message) {
        return new ApiException(400, code, message);
    }

    private static ApiException integrityError(String message) {
        return new ApiException(400, "CHUNK_INTEGRITY_ERROR", message);
    }

    private static ApiException expired() {
        return new ApiException(410, "UPLOAD_SESSION_EXPIRED", "上传会话已失效，请重新上传");
    }

    private static String safeMessage(String message) {
        if (message == null || message.isBlank()) {
            return "上传处理失败";
        }
        String single = message.replace('\n', ' ').replace('\r', ' ');
        return single.length() > 120 ? single.substring(0, 120) : single;
    }

    private static boolean isUniqueViolation(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof java.sql.SQLException sql
                    && sql.getMessage() != null
                    && sql.getMessage().toUpperCase(Locale.ROOT).contains("UNIQUE")) {
                return true;
            }
        }
        return false;
    }
}