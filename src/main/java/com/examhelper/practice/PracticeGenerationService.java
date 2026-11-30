package com.examhelper.practice;

import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.PracticeRequirement;
import com.examhelper.model.Models.QuestionUnit;
import com.examhelper.store.Db;
import com.examhelper.write.PromptBuilder.PracticeMaterial;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

@Service
public class PracticeGenerationService {

    public record Pack(String retrievalStatus, long latencyMs, List<PracticeCandidateRetriever.Candidate> candidates,
                       List<PracticeMaterial> materials, Map<String, QuestionUnit> unitsBySlot) {
    }

    private final Db db;
    private final PracticeRepository repository;
    private final PracticeCandidateRetriever retriever = new PracticeCandidateRetriever();

    public PracticeGenerationService(Db db, PracticeRepository repository) {
        this.db = db;
        this.repository = repository;
    }

    public Pack pack(String courseId, String chapter, PracticeRequirement requirement,
                     String taskId) {
        return pack(courseId, chapter, requirement, taskId, Set.of());
    }

    public Pack pack(String courseId, String chapter, PracticeRequirement requirement,
                     String taskId, Set<String> extraExcludedFamilies) {
        if (requirement == null || requirement.mode() == com.examhelper.model.DomainEnums.PracticeMode.NONE) {
            return new Pack("EMPTY", 0, List.of(), List.of(), Map.of());
        }
        long started = System.currentTimeMillis();
        long revision = currentRevision(courseId);
        List<QuestionUnit> units = repository.listUnits(courseId, revision);
        Map<String, DocumentRow> documents = new LinkedHashMap<>();
        db.listDocuments(courseId).forEach(document -> documents.put(document.id(), document));
        Set<String> used = new java.util.LinkedHashSet<>(repository.usedFamilies(taskId));
        if (extraExcludedFamilies != null) {
            used.addAll(extraExcludedFamilies);
        }
        List<PracticeCandidateRetriever.Candidate> candidates =
                retriever.retrieve(chapter, units, documents, used);
        int desired = desired(requirement);
        List<PracticeCandidateRetriever.Candidate> fresh = candidates.stream()
                .filter(candidate -> !candidate.usedInTask()).limit(desired).toList();
        List<PracticeMaterial> materials = new ArrayList<>();
        Map<String, QuestionUnit> unitsBySlot = new LinkedHashMap<>();
        int slot = 1;
        for (PracticeCandidateRetriever.Candidate candidate : fresh) {
            String citation = "P" + slot++;
            unitsBySlot.put(citation, candidate.unit());
            materials.add(new PracticeMaterial(citation, candidate.unit().unitId(),
                    candidate.unit().familyId(), candidate.unit().sourceRole(),
                    candidate.unit().stem(), candidate.unit().answerText(),
                    candidate.unit().analysisText(), candidate.document().relPath(),
                    candidate.unit().locations().isEmpty() ? "PAGE"
                            : candidate.unit().locations().get(0).locKind(),
                    candidate.unit().locations().isEmpty() ? 0
                            : candidate.unit().locations().get(0).locStart()));
        }
        String status = candidates.isEmpty() ? "EMPTY" : "OK";
        return new Pack(status, System.currentTimeMillis() - started, candidates, materials,
                unitsBySlot);
    }

    public long currentRevision(String courseId) {
        return db.countSql("SELECT COALESCE(current_revision,0) FROM course_index_state "
                + "WHERE course_id=?", courseId);
    }

    private static int desired(PracticeRequirement requirement) {
        return switch (requirement.mode()) {
            case EXACT -> requirement.target() == null ? 0 : requirement.target().intValue();
            case AT_LEAST -> (int) requirement.minimum();
            case AT_MOST -> requirement.userMaximum() == null
                    ? 0 : requirement.userMaximum().intValue();
            case NONE -> 0;
        };
    }
}