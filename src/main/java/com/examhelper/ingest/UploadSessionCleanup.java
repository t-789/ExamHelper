package com.examhelper.ingest;

import com.examhelper.model.Models.UploadSessionRow;
import com.examhelper.store.Db;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 未完成会话清理：启动时及按配置周期清理已过期的 UPLOADING 会话。
 * 只处理 updatedAt + TTL 已过期的非活动会话；MERGING 与仍在过期时间内的 UPLOADING
 * 不会被删除，正在写入/合并的请求持有同一把会话锁，与清理互斥。
 */
@Component
public class UploadSessionCleanup {

    private static final Logger log = LoggerFactory.getLogger(UploadSessionCleanup.class);
    private static final int CLEANUP_BATCH = 200;

    private final Db db;
    private final UploadStorage storage;

    public UploadSessionCleanup(Db db, UploadStorage storage) {
        this.db = db;
        this.storage = storage;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        cleanupExpired();
    }

    @Scheduled(initialDelayString = "${examhelper.upload.cleanup-interval-minutes:60}",
            fixedDelayString = "${examhelper.upload.cleanup-interval-minutes:60}",
            timeUnit = java.util.concurrent.TimeUnit.MINUTES)
    public void scheduledCleanup() {
        cleanupExpired();
    }

    /** 条件更新决定是否过期，文件系统清理只在数据库 CAS 成功后执行。 */
    public int cleanupExpired() {
        long now = System.currentTimeMillis();
        List<UploadSessionRow> candidates = db.listExpiredUploadSessions(now, CLEANUP_BATCH);
        int cleaned = 0;
        for (UploadSessionRow row : candidates) {
            synchronized (storage.lockOf(row.uploadId())) {
                if (!db.expireUploadSession(row.uploadId(), now)) {
                    continue;
                }
                storage.deleteSessionFiles(row.uploadId());
                cleaned++;
                log.info("upload session expired course={} uploadId={} updatedAt={} expiredAt={}",
                        row.courseId(), row.uploadId(), row.updatedAt(), row.expiresAt());
            }
        }
        if (cleaned > 0) {
            log.info("upload cleanup finished expired={} candidates={}", cleaned, candidates.size());
        }
        return cleaned;
    }
}