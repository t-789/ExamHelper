package com.examhelper.practice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.examhelper.config.ExamHelperProperties;
import com.examhelper.store.Db;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class QuestionIndexServiceTest {

    @TempDir
    Path dir;

    @Test
    void newFamilyWithNullRepresentativeDoesNotFailAndReindexSupersedesOldUnit() {
        ExamHelperProperties props = new ExamHelperProperties(dir.toString(), "", null, null,
                null, null, null, null, null, null, null, null);
        Db db = new Db(props);
        db.init();
        db.updateSql("INSERT INTO course(id,name,type,created_at) VALUES('c1','电路','HARD',1)");
        db.updateSql("INSERT INTO document(id,course_id,rel_path,role,status) "
                + "VALUES('d1','c1','期末试卷.pdf','EXAM','OK')");
        db.updateSql("INSERT INTO chunk(id,document_id,course_id,seq,loc_start,loc_end,loc_kind,"
                + "heading_path,text,est_tokens) VALUES('k1','d1','c1',0,1,1,'PAGE',"
                + "'期末试卷','第一题 已知电路参数，求支路电流。',20)");
        QuestionIndexService service = new QuestionIndexService(db, new PracticeRepository(db));

        assertEquals(1, service.indexCourse("c1"));
        String representative = db.querySql("SELECT representative_unit_id FROM question_family "
                + "WHERE course_id='c1'", rs -> rs.getString(1)).get(0);
        assertNotNull(representative);
        assertEquals(1, db.querySql("SELECT COUNT(*) FROM question_unit WHERE course_id='c1' "
                + "AND status='ACTIVE'", rs -> rs.getInt(1)).get(0));

        assertEquals(1, service.indexCourse("c1"));
        assertEquals(1, db.querySql("SELECT COUNT(*) FROM question_unit WHERE course_id='c1' "
                + "AND status='ACTIVE'", rs -> rs.getInt(1)).get(0));
        assertEquals(2, db.querySql("SELECT COUNT(*) FROM question_unit WHERE course_id='c1'",
                rs -> rs.getInt(1)).get(0));
        assertFalse(db.querySql("SELECT unit_id FROM question_unit WHERE unit_id=?",
                rs -> rs.getString(1), representative).isEmpty());
    }
}