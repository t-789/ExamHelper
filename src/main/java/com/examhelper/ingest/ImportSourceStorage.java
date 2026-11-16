package com.examhelper.ingest;

import com.examhelper.config.ExamHelperProperties;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collection;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 失败文件原始字节的受控存储边界。
 * 路径只由服务端随机 importJobId 与 documentId 组成，原始文件名和用户输入不进入路径；
 * 数据库保存内部相对键，API 永不返回该键或服务器绝对路径。
 */
@Component
public class ImportSourceStorage {

    private static final Logger log = LoggerFactory.getLogger(ImportSourceStorage.class);
    private static final String ROOT_NAME = "import-sources";
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9_-]{4,64}");
    private static final Pattern SOURCE_KEY = Pattern.compile(
            ROOT_NAME + "/([A-Za-z0-9_-]{4,64})/([A-Za-z0-9_-]{4,64})");

    private final Path root;

    public ImportSourceStorage(ExamHelperProperties props) {
        String dataDir = props.dataDir() == null || props.dataDir().isBlank()
                ? "./data" : props.dataDir();
        this.root = Path.of(dataDir, ROOT_NAME).toAbsolutePath().normalize();
    }

    public Path root() {
        return root;
    }

    /** 复制失败文件字节并返回内部相对键；写入临时文件后原子替换，避免半文件被登记。 */
    public String store(String importJobId, String documentId, Path source) throws IOException {
        requireSafeId(importJobId);
        requireSafeId(documentId);
        Path dir = jobDir(importJobId);
        Files.createDirectories(dir);
        Path target = dir.resolve(documentId).normalize();
        if (!target.startsWith(dir) || !dir.equals(target.getParent())) {
            throw new IllegalStateException("非法来源文件路径");
        }
        Path temp = dir.resolve(documentId + ".tmp-" + UUID.randomUUID());
        try {
            Files.copy(source, temp, StandardCopyOption.REPLACE_EXISTING);
            moveAtomically(temp, target);
        } finally {
            deleteQuietly(temp);
        }
        return key(importJobId, documentId);
    }

    public static String key(String importJobId, String documentId) {
        return ROOT_NAME + "/" + importJobId + "/" + documentId;
    }

    public Path resolve(String sourceKey) {
        Matcher m = sourceKey == null ? null : SOURCE_KEY.matcher(sourceKey);
        if (m == null || !m.matches()) {
            throw new IllegalStateException("非法来源键");
        }
        Path target = jobDir(m.group(1)).resolve(m.group(2)).normalize();
        if (!target.startsWith(root)) {
            throw new IllegalStateException("非法来源文件路径");
        }
        return target;
    }

    /** 非法或缺失的来源键一律视为不存在，不把内部异常扩散到接口。 */
    public boolean exists(String sourceKey) {
        try {
            return sourceKey != null && Files.isRegularFile(resolve(sourceKey));
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 删除单个来源；文件系统失败只留待启动对账，不反向否定已经提交的文档结果。 */
    public void delete(String sourceKey) {
        if (sourceKey == null) {
            return;
        }
        try {
            Path file = resolve(sourceKey);
            Files.deleteIfExists(file);
            deleteEmptyParent(file.getParent());
        } catch (Exception e) {
            log.warn("import source cleanup failed key={} reason={}", sourceKey, e.toString());
        }
    }

    public void deleteAll(Collection<String> sourceKeys) {
        if (sourceKeys == null) {
            return;
        }
        sourceKeys.forEach(this::delete);
    }

    /** 启动对账：只保留数据库仍引用的文件，删除孤儿文件与空目录。 */
    public void reconcile(Set<String> referencedKeys) {
        if (!Files.isDirectory(root)) {
            return;
        }
        int removed = 0;
        try (var stream = Files.walk(root, 2)) {
            for (Path path : stream.filter(Files::isRegularFile).toList()) {
                String relative = root.relativize(path).toString().replace('\\', '/');
                String key = ROOT_NAME + "/" + relative;
                if (referencedKeys == null || !referencedKeys.contains(key)) {
                    Files.deleteIfExists(path);
                    removed++;
                }
            }
        } catch (Exception e) {
            log.warn("import source reconcile failed reason={}", e.toString());
        }
        if (removed > 0) {
            pruneEmptyDirs();
            log.info("import source reconcile removed={}", removed);
        }
    }

    private void pruneEmptyDirs() {
        try (var stream = Files.walk(root)) {
            stream.filter(Files::isDirectory)
                    .sorted(java.util.Comparator.reverseOrder())
                    .filter(p -> !p.equals(root))
                    .forEach(this::deleteEmptyDir);
        } catch (Exception ignored) {
            // 目录清理失败不影响对账事实
        }
    }

    private void deleteEmptyParent(Path dir) {
        if (dir != null && !dir.equals(root)) {
            deleteEmptyDir(dir);
        }
    }

    private void deleteEmptyDir(Path dir) {
        try (var entries = Files.list(dir)) {
            if (entries.findAny().isEmpty()) {
                Files.deleteIfExists(dir);
            }
        } catch (Exception ignored) {
            // 目录非空或不可读
        }
    }

    private Path jobDir(String importJobId) {
        Path dir = root.resolve(importJobId).normalize();
        if (!dir.startsWith(root) || !root.equals(dir.getParent())) {
            throw new IllegalStateException("非法导入任务路径");
        }
        return dir;
    }

    private static void requireSafeId(String id) {
        if (id == null || !SAFE_ID.matcher(id).matches()) {
            throw new IllegalStateException("非法来源标识");
        }
    }

    private static void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // 临时文件清理失败不影响结果
        }
    }
}