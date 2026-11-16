package com.examhelper.ingest;

import com.examhelper.config.ExamHelperProperties;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 分片上传的文件系统边界：路径只由服务端生成的 uploadId 与片序号组成，
 * 原始文件名、客户端参数绝不进入路径。所有会话写入共用同一把会话锁，
 * 清理线程与分片/合并请求因此在进程内互斥。
 */
@Component
public class UploadStorage {

    private static final Logger log = LoggerFactory.getLogger(UploadStorage.class);
    private static final Pattern SAFE_UPLOAD_ID = Pattern.compile("[A-Za-z0-9_-]{4,64}");
    private static final String CHUNK_DIR = "chunks";

    private final Path root;
    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    public UploadStorage(ExamHelperProperties props) {
        String dataDir = props.dataDir() == null || props.dataDir().isBlank()
                ? "./data" : props.dataDir();
        this.root = Path.of(dataDir, "upload-sessions").toAbsolutePath().normalize();
    }

    public Path root() {
        return root;
    }

    /** 进程内会话锁；只用于同一 uploadId 的写入/合并/清理互斥。 */
    public Object lockOf(String uploadId) {
        return locks.computeIfAbsent(uploadId, key -> new Object());
    }

    public Path sessionDir(String uploadId) {
        return resolve(uploadId, "");
    }

    public Path chunkDir(String uploadId) {
        return resolve(uploadId, CHUNK_DIR);
    }

    public Path chunkFile(String uploadId, int chunkIndex) {
        return resolve(uploadId, CHUNK_DIR + "/" + chunkIndex + ".chunk");
    }

    public Path tempChunkFile(String uploadId, int chunkIndex) {
        return resolve(uploadId, CHUNK_DIR + "/" + chunkIndex + ".part-" + UUID.randomUUID());
    }

    public Path mergedFile(String uploadId) {
        return resolve(uploadId, "merged.zip");
    }

    public Path mergedTempFile(String uploadId) {
        return resolve(uploadId, "merged.tmp-" + UUID.randomUUID());
    }

    public Path workDir(String uploadId) {
        return resolve(uploadId, "work-" + UUID.randomUUID());
    }

    public String storageKey(String uploadId, int chunkIndex) {
        return "upload-sessions/" + uploadId + "/" + CHUNK_DIR + "/" + chunkIndex + ".chunk";
    }

    public boolean chunkIntact(String uploadId, int chunkIndex, long expectedSize, String sha256) {
        Path file = chunkFile(uploadId, chunkIndex);
        try {
            if (!Files.isRegularFile(file) || Files.size(file) != expectedSize) {
                return false;
            }
            return sha256.equalsIgnoreCase(sha256(file));
        } catch (Exception e) {
            return false;
        }
    }

    /** 原子替换目标文件；跨文件系统或文件系统不支持时退化为普通替换。 */
    public void moveAtomically(Path source, Path target) throws IOException {
        Files.createDirectories(target.getParent());
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public String sha256(Path file) throws IOException {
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

    /** 合并成功或会话过期后清理分片、合并包与临时目录；元数据仍保留在数据库。 */
    public void deleteSessionFiles(String uploadId) {
        Path dir = sessionDir(uploadId);
        deleteQuietly(dir);
    }

    public void deleteMergedTemps(String uploadId) {
        Path dir = sessionDir(uploadId);
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "merged.tmp-*")) {
            for (Path path : stream) {
                deleteQuietly(path);
            }
        } catch (IOException e) {
            log.warn("upload temp cleanup failed uploadId={} reason={}", uploadId, e.toString());
        }
    }

    public void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try (var stream = Files.walk(path)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    log.warn("upload file cleanup failed path={}", p.getFileName());
                }
            });
        } catch (IOException ignored) {
            // 文件可能已被清理
        }
    }

    private Path resolve(String uploadId, String relative) {
        if (uploadId == null || !SAFE_UPLOAD_ID.matcher(uploadId).matches()) {
            throw new IllegalStateException("非法上传会话标识");
        }
        Path base = root.resolve(uploadId).normalize();
        if (!base.startsWith(root)) {
            throw new IllegalStateException("非法上传会话路径");
        }
        if (relative.isEmpty()) {
            return base;
        }
        Path target = base.resolve(relative).normalize();
        if (!target.startsWith(base)) {
            throw new IllegalStateException("非法上传会话路径");
        }
        return target;
    }
}