package com.examhelper.index;

import com.examhelper.model.DomainEnums.ConsistencyStatus;
import com.examhelper.store.Db;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

@Service
public class CourseIndexConsistencyService {

    private final Db db;

    public CourseIndexConsistencyService(Db db) {
        this.db = db;
    }

    public synchronized long currentRevision(String courseId) {
        db.updateSql("INSERT INTO course_index_state(course_id,current_revision,consistency_status,"
                        + "current_map_version,current_blueprint_revision,updated_at) "
                        + "VALUES(?,0,'CURRENT',0,0,?) ON CONFLICT(course_id) DO NOTHING",
                courseId, System.currentTimeMillis());
        return db.countSql("SELECT current_revision FROM course_index_state WHERE course_id=?",
                courseId);
    }

    public ConsistencyStatus status(String courseId) {
        currentRevision(courseId);
        List<String> values = db.querySql("SELECT consistency_status FROM course_index_state "
                + "WHERE course_id=?", rs -> rs.getString(1), courseId);
        return values.isEmpty() ? ConsistencyStatus.CURRENT
                : ConsistencyStatus.valueOf(values.get(0));
    }

    public synchronized void beginRebuild(String courseId) {
        currentRevision(courseId);
        db.updateSql("UPDATE course_index_state SET consistency_status='REBUILDING',updated_at=? "
                + "WHERE course_id=?", System.currentTimeMillis(), courseId);
    }

    public synchronized void markCurrent(String courseId, long mapVersion) {
        long revision = currentRevision(courseId);
        db.updateSql("UPDATE course_index_state SET consistency_status='CURRENT',"
                        + "current_map_version=?,current_blueprint_revision=?,updated_at=? "
                        + "WHERE course_id=?",
                mapVersion, revision, System.currentTimeMillis(), courseId);
        db.updateSql("UPDATE course_index_change SET status='APPLIED' "
                + "WHERE course_id=? AND revision=? AND status<>'APPLIED'", courseId, revision);
    }

    public void requireCanGenerate(String courseId) {
        ConsistencyStatus status = status(courseId);
        if (status != ConsistencyStatus.CURRENT) {
            throw new com.examhelper.web.ApiException(409, "INDEX_REBUILD_REQUIRED",
                    "资料角色已变化，请先完成增量重建", Map.of("consistencyStatus", status.name()));
        }
    }

    public List<String> pendingDocumentIds(String courseId) {
        long revision = currentRevision(courseId);
        return db.querySql("SELECT document_id FROM course_index_change "
                + "WHERE course_id=? AND revision=? AND status<>'APPLIED'",
                rs -> rs.getString(1), courseId, revision);
    }
}