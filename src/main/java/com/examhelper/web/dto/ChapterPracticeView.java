package com.examhelper.web.dto;

import com.examhelper.model.DomainEnums.PracticeMode;
import java.util.List;

public record ChapterPracticeView(
        PracticeMode mode,
        Long target,
        long minimum,
        Long userMaximum,
        List<PracticeCandidateView> candidates
) {
    public ChapterPracticeView {
        candidates = candidates == null ? List.of() : List.copyOf(candidates);
    }
}