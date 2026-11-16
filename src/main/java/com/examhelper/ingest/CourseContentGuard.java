package com.examhelper.ingest;

import com.examhelper.index.IndexExecutionRegistry;
import com.examhelper.model.Models.IndexJobRow;
import com.examhelper.store.Db;
import com.examhelper.web.ApiException;
import org.springframework.stereotype.Service;

/**
 * 课程内容变更准入：导入、索引、单文件重试互斥，避免在课程资料变化时合并导入或启动索引。
 * 只影响目标课程，其他课程不受牵连。
 */
@Service
public class CourseContentGuard {

    private final Db db;
    private final IngestService ingest;
    private final IndexExecutionRegistry registry;

    public CourseContentGuard(Db db, IngestService ingest, IndexExecutionRegistry registry) {
        this.db = db;
        this.ingest = ingest;
        this.registry = registry;
    }

    public void assertStable(String courseId) {
        if (ingest.isActivelyImporting(courseId)) {
            throw conflict("课程资料正在导入，请稍后再试");
        }
        if (registry.isRunning(courseId)) {
            throw conflict("索引任务正在运行，请稍后再试");
        }
        IndexJobRow job = db.currentIndexJob(courseId);
        if (job != null && "RUNNING".equals(job.status())) {
            throw conflict("索引任务正在运行，请稍后再试");
        }
        if (db.hasActiveDocumentRetry(courseId)) {
            throw conflict("课程资料正在重试处理，请稍后再试");
        }
    }

    private static ApiException conflict(String message) {
        return new ApiException(409, "COURSE_CONTENT_CHANGING", message);
    }
}