package com.examhelper.index;

import com.examhelper.model.Models.DocumentRow;
import com.examhelper.store.Db;
import com.examhelper.util.Json;
import com.examhelper.web.ApiException;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

@Service
public class DocumentRoleService {

    public record Result(DocumentRow document, boolean changed, boolean rebuildRequired,
                         long revision) {
    }

    private final Db db;

    public DocumentRoleService(Db db) {
        this.db = db;
    }

    public Result updateRole(String courseId, String documentId, String role) {
        DocumentRow document = db.getDocument(documentId);
        if (document == null || !courseId.equals(document.courseId())) {
            throw ApiException.notFound("资料不存在");
        }
        if (role.equals(document.role())) {
            return new Result(document, false, false, currentRevision(courseId));
        }
        if (db.countSql("SELECT COUNT(*) FROM task WHERE course_id=? AND status IN "
                + "('PENDING','RUNNING')", courseId) > 0
                || db.countSql("SELECT COUNT(*) FROM index_job WHERE course_id=? AND status='RUNNING'",
                courseId) > 0) {
            throw new ApiException(409, "COURSE_CONTENT_CHANGING", "课程正在索引或生成，暂不能修改资料角色");
        }
        return db.inTransaction(() -> {
            ensureState(courseId);
            long revision = currentRevision(courseId) + 1;
            db.updateSql("UPDATE document SET role=? WHERE id=?", role, documentId);
            db.updateSql("UPDATE course_index_state SET current_revision=?,"
                            + "consistency_status='REBUILD_REQUIRED',updated_at=? WHERE course_id=?",
                    revision, System.currentTimeMillis(), courseId);
            db.updateSql("INSERT INTO course_index_change(change_id,course_id,document_id,from_role,"
                            + "to_role,revision,status,created_at) VALUES(?,?,?,?,?,?,?,?)",
                    Json.id(), courseId, documentId, document.role(), role, revision,
                    "PENDING", System.currentTimeMillis());
            return new Result(db.getDocument(documentId), true, true, revision);
        });
    }

    private void ensureState(String courseId) {
        db.updateSql("INSERT INTO course_index_state(course_id,current_revision,consistency_status,"
                        + "current_map_version,current_blueprint_revision,updated_at) "
                        + "VALUES(?,0,'CURRENT',0,0,?) ON CONFLICT(course_id) DO NOTHING",
                courseId, System.currentTimeMillis());
    }

    private long currentRevision(String courseId) {
        ensureState(courseId);
        return db.countSql("SELECT current_revision FROM course_index_state WHERE course_id=?",
                courseId);
    }
}