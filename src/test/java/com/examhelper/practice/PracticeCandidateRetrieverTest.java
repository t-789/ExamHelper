package com.examhelper.practice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.model.DomainEnums.BankCategory;
import com.examhelper.model.DomainEnums.QuestionUnitStatus;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.QuestionUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PracticeCandidateRetrieverTest {

    private final PracticeCandidateRetriever retriever = new PracticeCandidateRetriever();

    @Test
    void usedQuestionAlwaysSortsAfterFreshQuestion() {
        QuestionUnit usedNumber = unit("u1", "f1", BankCategory.EXAM, List.of(1), "第一章 极限");
        QuestionUnit freshName = unit("u2", "f2", BankCategory.HOMEWORK, List.of(),
                "第一章 极限的计算");
        DocumentRow exam = document("d1", "exam.pdf");
        DocumentRow homework = document("d2", "homework.pdf");

        List<PracticeCandidateRetriever.Candidate> result = retriever.retrieve("第一章 极限",
                List.of(usedNumber, freshName), Map.of("d1", exam, "d2", homework), Set.of("f1"));

        assertEquals(2, result.size());
        assertEquals("u2", result.get(0).unit().unitId());
        assertFalse(result.get(0).usedInTask());
        assertEquals("u1", result.get(1).unit().unitId());
        assertTrue(result.get(1).usedInTask());
    }

    @Test
    void genericBodyWordsDoNotCreateCandidates() {
        QuestionUnit unrelated = unit("u1", "f1", BankCategory.EXAM, List.of(),
                "讨论一般问题");
        List<PracticeCandidateRetriever.Candidate> result = retriever.retrieve("第一章 极限",
                List.of(unrelated), Map.of("d1", document("d1", "资料.pdf")), Set.of());
        assertTrue(result.isEmpty());
    }

    private static QuestionUnit unit(String id, String family, BankCategory role,
                                     List<Integer> chapters, String stem) {
        return new QuestionUnit(id, family, "c1", "d1", role, 0, stem, stem, null, null,
                chapters, 0, QuestionUnitStatus.ACTIVE, List.of());
    }

    private static DocumentRow document(String id, String path) {
        return new DocumentRow(id, "c1", path, "pdf", "EXAM", 1, 10, 10, 0, "", "OK",
                10, 0, 0);
    }
}