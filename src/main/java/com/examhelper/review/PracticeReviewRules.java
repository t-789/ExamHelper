package com.examhelper.review;

import com.examhelper.model.DomainEnums.PracticeMode;
import com.examhelper.model.DomainEnums.PracticeSourceKind;
import com.examhelper.model.Models.PracticeRequirement;
import com.examhelper.model.Models.QuestionUnit;
import com.examhelper.model.Models.WriterPractice;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class PracticeReviewRules {

    public static final String COUNT_MISMATCH = "PRACTICE_COUNT_MISMATCH";
    public static final String FABRICATED_SOURCE = "FABRICATED_BANK_SOURCE";
    public static final String INVALID_P = "INVALID_P_CITATION";
    public static final String LANGUAGE_MISMATCH = "PRACTICE_LANGUAGE_MISMATCH";

    public List<ReviewFinding> check(String chapter, PracticeRequirement requirement,
                                     List<WriterPractice> practices,
                                     Map<String, QuestionUnit> unitsBySlot, boolean stopped) {
        return check(chapter, requirement, practices, unitsBySlot, stopped, "zh");
    }

    public List<ReviewFinding> check(String chapter, PracticeRequirement requirement,
                                     List<WriterPractice> practices,
                                     Map<String, QuestionUnit> unitsBySlot, boolean stopped,
                                     String language) {
        boolean english = "en".equalsIgnoreCase(language);
        List<ReviewFinding> findings = new ArrayList<>();
        List<WriterPractice> list = practices == null ? List.of() : practices;
        if (!stopped && !matchesCount(requirement, list.size())) {
            findings.add(ReviewFinding.rule(COUNT_MISMATCH, ReviewFinding.FATAL, null,
                    "章节「" + chapter + "」实际题目数 " + list.size() + " 不符合题量约束"));
        }
        Set<String> identities = new LinkedHashSet<>();
        for (WriterPractice practice : list) {
            if (practice.sourceKind() == PracticeSourceKind.SELF) {
                if (practice.bankCategory() != null || practice.processing() != null
                        || !practice.pSlots().isEmpty()) {
                    findings.add(ReviewFinding.rule(FABRICATED_SOURCE, ReviewFinding.FATAL, null,
                            "章节「" + chapter + "」自编题声明了题库来源"));
                }
            } else {
                if (practice.pSlots().isEmpty() || practice.bankCategory() == null
                        || practice.processing() == null) {
                    findings.add(ReviewFinding.rule(FABRICATED_SOURCE, ReviewFinding.FATAL, null,
                            "章节「" + chapter + "」题库题缺少完整题库属性"));
                }
                for (String slot : practice.pSlots()) {
                    QuestionUnit unit = unitsBySlot == null ? null : unitsBySlot.get(slot);
                    if (unit == null) {
                        findings.add(ReviewFinding.rule(INVALID_P, ReviewFinding.FATAL, slot,
                                "章节「" + chapter + "」题目引用了无效 P 槽位 " + slot));
                    } else if (unit.sourceRole() != practice.bankCategory()) {
                        findings.add(ReviewFinding.rule(FABRICATED_SOURCE, ReviewFinding.FATAL, slot,
                                "章节「" + chapter + "」题库类别与 P 资料角色不一致"));
                    }
                }
            }
            if (practice.identityText() != null && !practice.identityText().isBlank()
                    && !identities.add(practice.identityText().strip())) {
                findings.add(ReviewFinding.rule(FABRICATED_SOURCE, ReviewFinding.WARNING, null,
                        "章节「" + chapter + "」出现同章重复题目"));
            }
            if (english) {
                String combined = (practice.stem() == null ? "" : practice.stem()) + "\n"
                        + (practice.answer() == null ? "" : practice.answer()) + "\n"
                        + (practice.analysis() == null ? "" : practice.analysis());
                if (ReviewRules.containsSubstantialChinese(combined, true)) {
                    findings.add(ReviewFinding.rule(LANGUAGE_MISMATCH, ReviewFinding.FATAL, null,
                            "Chapter \"" + chapter + "\" contains a practice item with untranslated "
                                    + "Chinese text; translate every stem, answer, and analysis into English."));
                }
            }
        }
        return findings;
    }

    public boolean matchesCount(PracticeRequirement requirement, int actual) {
        if (requirement == null) {
            return actual == 0;
        }
        return switch (requirement.mode()) {
            case NONE -> actual == 0;
            case EXACT -> requirement.target() != null && actual == requirement.target();
            case AT_LEAST -> actual >= requirement.minimum();
            case AT_MOST -> requirement.userMaximum() != null
                    && actual <= requirement.userMaximum();
        };
    }

    public int targetCount(PracticeRequirement requirement) {
        if (requirement == null) {
            return 0;
        }
        return switch (requirement.mode()) {
            case EXACT -> requirement.target() == null ? 0 : requirement.target().intValue();
            case AT_LEAST -> (int) requirement.minimum();
            case AT_MOST -> requirement.userMaximum() == null
                    ? 0 : requirement.userMaximum().intValue();
            case NONE -> 0;
        };
    }
}