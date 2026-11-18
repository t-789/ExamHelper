package com.examhelper.web.dto;

import com.examhelper.model.DomainEnums.BankCategory;
import com.examhelper.model.Models.QuestionLocation;
import java.util.List;

public record QuestionUnitView(
        String unitId,
        String familyId,
        BankCategory sourceRole,
        String fullText,
        String answerText,
        String analysisText,
        List<QuestionLocation> locations,
        String documentPath
) {
    public QuestionUnitView {
        locations = locations == null ? List.of() : List.copyOf(locations);
    }
}