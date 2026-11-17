package com.examhelper.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.model.DomainEnums.AnswerOrigin;
import com.examhelper.model.DomainEnums.BankCategory;
import com.examhelper.model.DomainEnums.PracticeMode;
import com.examhelper.model.DomainEnums.PracticeProcessing;
import com.examhelper.model.DomainEnums.PracticeSourceKind;
import com.examhelper.model.DomainEnums.QuestionUnitStatus;
import com.examhelper.model.Models.PracticeRequirement;
import com.examhelper.model.Models.QuestionUnit;
import com.examhelper.model.Models.WriterPractice;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PracticeReviewRulesTest {

    private final PracticeReviewRules rules = new PracticeReviewRules();

    @Test
    void detectsCountSourceAndInvalidP() {
        PracticeRequirement exact = PracticeRequirement.exact(2);
        WriterPractice selfLabeledBank = new WriterPractice("题", "答", "解",
                PracticeSourceKind.SELF, BankCategory.EXAM, PracticeProcessing.ORIGINAL,
                AnswerOrigin.MODEL_DERIVED, List.of(), List.of("S1"), "题");
        List<ReviewFinding> findings = rules.check("第一章", exact, List.of(selfLabeledBank),
                Map.of(), false);

        assertTrue(findings.stream().anyMatch(f -> PracticeReviewRules.COUNT_MISMATCH
                .equals(f.rule()) && f.fatal()));
        assertTrue(findings.stream().anyMatch(f -> PracticeReviewRules.FABRICATED_SOURCE
                .equals(f.rule()) && f.fatal()));
    }

    @Test
    void acceptsValidBankAndCountSemantics() {
        QuestionUnit unit = new QuestionUnit("u1", "f1", "c1", "d1", BankCategory.EXAM, 0,
                "题干", "题干", "答案", "解析", List.of(), 0, QuestionUnitStatus.ACTIVE,
                List.of());
        WriterPractice bank = new WriterPractice("题干", "答案", "解析",
                PracticeSourceKind.BANK, BankCategory.EXAM, PracticeProcessing.ORIGINAL,
                AnswerOrigin.SOURCE, List.of("P1"), List.of(), "题干");
        assertTrue(rules.check("第一章", PracticeRequirement.exact(1), List.of(bank),
                Map.of("P1", unit), false).isEmpty());
        assertTrue(rules.matchesCount(PracticeRequirement.atLeast(1), 3));
        assertTrue(rules.matchesCount(PracticeRequirement.atMost(3), 0));
        assertTrue(rules.matchesCount(new PracticeRequirement(PracticeMode.NONE, null, 0, null), 0));
    }
}