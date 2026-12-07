package com.examhelper.practice;

import com.examhelper.model.DomainEnums.AnswerOrigin;
import com.examhelper.model.DomainEnums.BankCategory;
import com.examhelper.model.DomainEnums.PracticeProcessing;
import com.examhelper.model.DomainEnums.PracticeSourceKind;
import com.examhelper.model.DomainEnums.QuestionUnitStatus;
import com.examhelper.model.Models.PracticeCitation;
import com.examhelper.model.Models.QuestionLocation;
import com.examhelper.model.Models.QuestionUnit;
import com.examhelper.model.Models.SectionRow;
import com.examhelper.model.Models.WriterPractice;
import com.examhelper.store.Db;
import com.examhelper.util.Json;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Repository;

@Repository
public class PracticeRepository {

    private final Db db;
    private final QuestionIdentityService identity = new QuestionIdentityService();

    public PracticeRepository(Db db) {
        this.db = db;
    }

    public synchronized int replaceDocument(String courseId, String documentId, String role,
                                            long revision, List<QuestionUnitExtractor.Draft> drafts) {
        if (!"EXAM".equals(role) && !"HOMEWORK".equals(role)) {
            return supersedeDocument(courseId, documentId, revision);
        }
        if (drafts == null || drafts.isEmpty()) {
            return supersedeDocument(courseId, documentId, revision);
        }
        return db.inTransaction(() -> {
            supersedeRows(courseId, documentId, revision);
            int ordinal = 0;
            for (QuestionUnitExtractor.Draft draft : drafts) {
                String exact = identity.exactKey(draft.stem());
                List<String> familyIds = db.querySql(
                        "SELECT family_id FROM question_family WHERE course_id=? AND exact_key=?",
                        rs -> rs.getString(1), courseId, exact);
                String familyId = familyIds.isEmpty() ? Json.id() : familyIds.get(0);
                if (familyIds.isEmpty()) {
                    db.updateSql("INSERT INTO question_family(family_id,course_id,exact_key,"
                                    + "near_fingerprint,representative_unit_id,created_at) "
                                    + "VALUES(?,?,?,?,?,?)",
                            familyId, courseId, exact, identity.nearFingerprint(draft.stem()),
                            null, System.currentTimeMillis());
                }
                String unitId = Json.id();
                db.updateSql("INSERT INTO question_unit(unit_id,family_id,course_id,document_id,"
                                + "source_role,ordinal,stem,full_text,answer_text,analysis_text,"
                                + "chapter_numbers_json,source_revision,status,created_at) "
                                + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        unitId, familyId, courseId, documentId, role, ordinal++, draft.stem(),
                        draft.fullText(), draft.answerText(), draft.analysisText(),
                        Json.write(draft.chapterNumbers()), revision,
                        QuestionUnitStatus.ACTIVE.name(), System.currentTimeMillis());
                int part = 0;
                for (QuestionLocation location : draft.locations()) {
                    db.updateSql("INSERT INTO question_unit_chunk(unit_id,part_ordinal,chunk_id,"
                                    + "char_start,char_end,loc_kind,loc_start,loc_end) "
                                    + "VALUES(?,?,?,?,?,?,?,?)",
                            unitId, part++, location.chunkId(), location.charStart(),
                            location.charEnd(), location.locKind(), location.locStart(),
                            location.locEnd());
                }
                Object representative = db.querySql(
                        "SELECT representative_unit_id FROM question_family WHERE family_id=? "
                                + "AND representative_unit_id IS NOT NULL",
                        rs -> rs.getString(1), familyId).stream().findFirst().orElse(null);
                if (representative == null) {
                    db.updateSql("UPDATE question_family SET representative_unit_id=? "
                            + "WHERE family_id=?", unitId, familyId);
                }
            }
            return ordinal;
        });
    }

    private int supersedeDocument(String courseId, String documentId, long revision) {
        return db.inTransaction(() -> {
            supersedeRows(courseId, documentId, revision);
            return 0;
        });
    }

    private void supersedeRows(String courseId, String documentId, long revision) {
        db.updateSql("UPDATE question_unit SET status='SUPERSEDED' "
                + "WHERE course_id=? AND document_id=?", courseId, documentId);
    }

    public List<QuestionUnit> listUnits(String courseId, long revision) {
        List<QuestionUnit> units = db.querySql(
                "SELECT unit_id,family_id,course_id,document_id,source_role,ordinal,stem,full_text,"
                        + "answer_text,analysis_text,chapter_numbers_json,source_revision,status "
                        + "FROM question_unit WHERE course_id=? AND status='ACTIVE' "
                        + "AND source_revision=? ORDER BY document_id,ordinal",
                rs -> new QuestionUnit(rs.getString("unit_id"), rs.getString("family_id"),
                        rs.getString("course_id"), rs.getString("document_id"),
                        BankCategory.valueOf(rs.getString("source_role")),
                        rs.getInt("ordinal"), rs.getString("stem"), rs.getString("full_text"),
                        rs.getString("answer_text"), rs.getString("analysis_text"),
                        chapters(rs.getString("chapter_numbers_json")), rs.getLong("source_revision"),
                        QuestionUnitStatus.valueOf(rs.getString("status")), List.of()),
                courseId, revision);
        List<QuestionUnit> result = new ArrayList<>();
        for (QuestionUnit unit : units) {
            result.add(new QuestionUnit(unit.unitId(), unit.familyId(), unit.courseId(),
                    unit.documentId(), unit.sourceRole(), unit.ordinal(), unit.stem(),
                    unit.fullText(), unit.answerText(), unit.analysisText(),
                    unit.declaredChapterNumbers(), unit.sourceRevision(), unit.status(),
                    locations(unit.unitId())));
        }
        return result;
    }

    public QuestionUnit getUnit(String unitId) {
        List<QuestionUnit> units = db.querySql(
                "SELECT unit_id,family_id,course_id,document_id,source_role,ordinal,stem,full_text,"
                        + "answer_text,analysis_text,chapter_numbers_json,source_revision,status "
                        + "FROM question_unit WHERE unit_id=?",
                rs -> new QuestionUnit(rs.getString("unit_id"), rs.getString("family_id"),
                        rs.getString("course_id"), rs.getString("document_id"),
                        BankCategory.valueOf(rs.getString("source_role")),
                        rs.getInt("ordinal"), rs.getString("stem"), rs.getString("full_text"),
                        rs.getString("answer_text"), rs.getString("analysis_text"),
                        chapters(rs.getString("chapter_numbers_json")), rs.getLong("source_revision"),
                        QuestionUnitStatus.valueOf(rs.getString("status")), List.of()),
                unitId);
        if (units.isEmpty()) {
            return null;
        }
        QuestionUnit unit = units.get(0);
        return new QuestionUnit(unit.unitId(), unit.familyId(), unit.courseId(), unit.documentId(),
                unit.sourceRole(), unit.ordinal(), unit.stem(), unit.fullText(), unit.answerText(),
                unit.analysisText(), unit.declaredChapterNumbers(), unit.sourceRevision(),
                unit.status(), locations(unitId));
    }

    public Set<String> usedFamilies(String taskId) {
        return new LinkedHashSet<>(db.querySql(
                "SELECT family_id FROM task_question_usage WHERE task_id=?", rs -> rs.getString(1),
                taskId));
    }

    private List<QuestionLocation> locations(String unitId) {
        return db.querySql(
                "SELECT chunk_id,part_ordinal,char_start,char_end,loc_kind,loc_start,loc_end "
                        + "FROM question_unit_chunk WHERE unit_id=? ORDER BY part_ordinal",
                rs -> new QuestionLocation(rs.getString("chunk_id"), rs.getInt("part_ordinal"),
                        nullableInt(rs, "char_start"), nullableInt(rs, "char_end"),
                        rs.getString("loc_kind"), rs.getInt("loc_start"), rs.getInt("loc_end")),
                unitId);
    }

    private static List<Integer> chapters(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<Integer> values = new ArrayList<>();
            Json.MAPPER.readTree(json).forEach(node -> values.add(node.asInt()));
            return values;
        } catch (Exception e) {
            return List.of();
        }
    }

    public record BatchItem(WriterPractice practice, String familyId,
                            Map<String, String> slotTargets, boolean reused,
                            String reusedFromPracticeId, String firstChapter) {
    }

    public record Delivered(String practiceId, String taskId, String sectionId, String chapterKey,
                            int chapterIndex, int practiceIndex, WriterPractice practice,
                            String familyId, boolean reused, String firstChapter) {
    }

    public record ChapterCommit(SectionRow section, int chapterIndex, String retrievalStatus,
                                long retrievalLatencyMs, boolean rewritten, int fatalCount,
                                List<BatchItem> items) {
    }

    public static String resolveSlotTarget(Map<String, String> slotTargets, String kind,
                                           String slot) {
        if (slotTargets == null || slot == null || slot.isBlank()) {
            return null;
        }
        String qualified = kind == null || kind.isBlank() ? null : slotTargets.get(kind + ":" + slot);
        if (qualified != null && !qualified.isBlank()) {
            return qualified;
        }
        String direct = slotTargets.get(slot);
        return direct != null && !direct.isBlank() ? direct : null;
    }

    public int countActiveFamilies(String courseId, long revision) {
        return (int) db.countSql(
                "SELECT COUNT(DISTINCT qu.family_id) FROM question_unit qu "
                        + "JOIN document d ON d.id = qu.document_id "
                        + "WHERE qu.course_id=? AND qu.status='ACTIVE' "
                        + "AND qu.source_revision=? AND d.status='OK'",
                courseId, revision);
    }

    public void commitChapter(String taskId, ChapterCommit commit) {
        db.inTransaction(() -> {
            db.updateSql("DELETE FROM task_practice_citation WHERE practice_id IN "
                            + "(SELECT practice_id FROM task_practice WHERE task_id=? "
                            + "AND chapter_key=?)",
                    taskId, commit.section().chapter());
            db.updateSql("DELETE FROM task_practice WHERE task_id=? AND chapter_key=?",
                    taskId, commit.section().chapter());
            db.insertSection(commit.section());
            db.updateSql("INSERT INTO chapter_generation_state(task_id,chapter_key,rewrite_used,"
                            + "status,fatal_count,retrieval_status,retrieval_latency_ms,updated_at) "
                            + "VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(task_id,chapter_key) DO UPDATE SET "
                            + "rewrite_used=excluded.rewrite_used,status=excluded.status,"
                            + "fatal_count=excluded.fatal_count,retrieval_status=excluded.retrieval_status,"
                            + "retrieval_latency_ms=excluded.retrieval_latency_ms,"
                            + "updated_at=excluded.updated_at",
                    taskId, commit.section().chapter(), commit.rewritten() ? 1 : 0,
                    commit.retrievalStatus(), commit.fatalCount(), commit.retrievalStatus(),
                    commit.retrievalLatencyMs(), System.currentTimeMillis());
            int practiceIndex = 0;
            for (BatchItem item : commit.items()) {
                WriterPractice practice = item.practice();
                if (practice == null || practice.stem() == null || practice.stem().isBlank()) {
                    continue;
                }
                String practiceId = Json.id();
                String answer = practice.answer() == null || practice.answer().isBlank()
                        ? "见解析" : practice.answer();
                String analysis = practice.analysis() == null || practice.analysis().isBlank()
                        ? "见参考答案" : practice.analysis();
                db.updateSql("INSERT INTO task_practice(practice_id,task_id,section_id,chapter_key,"
                                + "chapter_index,practice_index,stem,answer,analysis,identity_text,"
                                + "source_kind,bank_category,processing,answer_origin,family_id,"
                                + "reused_from_practice_id,cross_chapter_reuse,created_at) "
                                + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        practiceId, taskId, commit.section().id(), commit.section().chapter(),
                        commit.chapterIndex(), practiceIndex++, practice.stem(), answer,
                        analysis, practice.identityText(), practice.sourceKind().name(),
                        practice.bankCategory() == null ? null : practice.bankCategory().name(),
                        practice.processing() == null ? null : practice.processing().name(),
                        practice.answerOrigin().name(), item.familyId(),
                        item.reusedFromPracticeId(), item.reused() ? 1 : 0,
                        System.currentTimeMillis());
                for (String slot : new LinkedHashSet<>(practice.pSlots())) {
                    String targetId = resolveSlotTarget(item.slotTargets(), "P", slot);
                    if (targetId != null) {
                        db.updateSql("INSERT INTO task_practice_citation(practice_id,slot_kind,slot,"
                                        + "target_id) VALUES(?,?,?,?)",
                                practiceId, "P", slot, targetId);
                    }
                }
                for (String slot : new LinkedHashSet<>(practice.sSlots())) {
                    String targetId = resolveSlotTarget(item.slotTargets(), "S", slot);
                    if (targetId != null) {
                        db.updateSql("INSERT INTO task_practice_citation(practice_id,slot_kind,slot,"
                                        + "target_id) VALUES(?,?,?,?)",
                                practiceId, "S", slot, targetId);
                    }
                }
                if (practice.sourceKind() == PracticeSourceKind.BANK && item.familyId() != null) {
                    int updated = db.updateSql("UPDATE task_question_usage SET use_count=use_count+1,"
                                    + "last_used_at=? WHERE task_id=? AND family_id=?",
                            System.currentTimeMillis(), taskId, item.familyId());
                    if (updated == 0) {
                        db.updateSql("INSERT INTO task_question_usage(task_id,family_id,"
                                        + "first_chapter_key,first_chapter_index,first_practice_id,"
                                        + "use_count,first_used_at,last_used_at) "
                                        + "VALUES(?,?,?,?,?,1,?,?)",
                                taskId, item.familyId(), commit.section().chapter(),
                                commit.chapterIndex(), practiceId, System.currentTimeMillis(),
                                System.currentTimeMillis());
                    }
                }
            }
            return null;
        });
    }

    public List<Delivered> listPractices(String taskId) {
        List<Delivered> rows = db.querySql(
                "SELECT practice_id,task_id,section_id,chapter_key,chapter_index,practice_index,"
                        + "stem,answer,analysis,identity_text,source_kind,bank_category,processing,"
                        + "answer_origin,family_id,cross_chapter_reuse,reused_from_practice_id "
                        + "FROM task_practice WHERE task_id=? ORDER BY chapter_index,practice_index",
                rs -> new Delivered(rs.getString("practice_id"), rs.getString("task_id"),
                        rs.getString("section_id"), rs.getString("chapter_key"),
                        rs.getInt("chapter_index"), rs.getInt("practice_index"),
                        new WriterPractice(rs.getString("stem"), rs.getString("answer"),
                                rs.getString("analysis"),
                                PracticeSourceKind.valueOf(rs.getString("source_kind")),
                                nullableCategory(rs.getString("bank_category")),
                                nullableProcessing(rs.getString("processing")),
                                AnswerOrigin.valueOf(rs.getString("answer_origin")),
                                citationSlots(rs.getString("practice_id"), "P"),
                                citationSlots(rs.getString("practice_id"), "S"),
                                rs.getString("identity_text")),
                        rs.getString("family_id"), rs.getInt("cross_chapter_reuse") != 0, null),
                taskId);
        List<Delivered> result = new ArrayList<>();
        for (Delivered row : rows) {
            String first = db.querySql("SELECT first_chapter_key FROM task_question_usage "
                            + "WHERE task_id=? AND family_id=?", rs -> rs.getString(1),
                    taskId, row.familyId()).stream().findFirst().orElse(null);
            result.add(new Delivered(row.practiceId(), row.taskId(), row.sectionId(),
                    row.chapterKey(), row.chapterIndex(), row.practiceIndex(), row.practice(),
                    row.familyId(), row.reused(), first));
        }
        return result;
    }

    public String targetId(String practiceId, String kind, String slot) {
        return db.querySql("SELECT target_id FROM task_practice_citation "
                        + "WHERE practice_id=? AND slot_kind=? AND slot=?",
                rs -> rs.getString(1), practiceId, kind, slot).stream().findFirst().orElse(null);
    }

    public Map<String, String> targets(String practiceId) {
        Map<String, String> result = new LinkedHashMap<>();
        db.querySql("SELECT slot_kind,slot,target_id FROM task_practice_citation WHERE practice_id=?",
                rs -> {
                    result.put(rs.getString("slot_kind") + ":" + rs.getString("slot"),
                            rs.getString("target_id"));
                    return null;
                }, practiceId);
        return result;
    }

    private List<String> citationSlots(String practiceId, String kind) {
        return db.querySql("SELECT slot FROM task_practice_citation "
                        + "WHERE practice_id=? AND slot_kind=? ORDER BY slot",
                rs -> rs.getString(1), practiceId, kind);
    }

    private static BankCategory nullableCategory(String value) {
        return value == null ? null : BankCategory.valueOf(value);
    }

    private static PracticeProcessing nullableProcessing(String value) {
        return value == null ? null : PracticeProcessing.valueOf(value);
    }

    private static Integer nullableInt(java.sql.ResultSet rs, String column)
            throws java.sql.SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }
}