package com.examhelper.web.dto;

import com.examhelper.model.DomainEnums.PracticeMatchType;
import java.util.List;

public record PracticeCandidateView(
        String slot,
        String questionUnitId,
        String familyId,
        PracticeMatchType matchType,
        List<String> matchedTerms,
        boolean usedInTask
) {
    public PracticeCandidateView {
        matchedTerms = matchedTerms == null ? List.of() : List.copyOf(matchedTerms);
    }
}