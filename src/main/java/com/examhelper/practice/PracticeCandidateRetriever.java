package com.examhelper.practice;

import com.examhelper.model.DomainEnums.BankCategory;
import com.examhelper.model.DomainEnums.PracticeMatchType;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.QuestionUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class PracticeCandidateRetriever {

    public record Candidate(QuestionUnit unit, DocumentRow document, PracticeMatchType matchType,
                            List<String> matchedTerms, boolean usedInTask) {
        public Candidate {
            matchedTerms = matchedTerms == null ? List.of() : List.copyOf(matchedTerms);
        }
    }

    private final ChapterNumberParser chapterNumbers = new ChapterNumberParser();
    private final ChapterNameMatcher nameMatcher = new ChapterNameMatcher();

    public List<Candidate> retrieve(String chapterName, List<QuestionUnit> units,
                                    Map<String, DocumentRow> documents, Set<String> usedFamilies) {
        List<Candidate> result = new ArrayList<>();
        int chapter = chapterNumbers.parse(chapterName);
        for (QuestionUnit unit : units) {
            DocumentRow document = documents.get(unit.documentId());
            if (document == null || !"OK".equals(document.status())) {
                continue;
            }
            boolean used = usedFamilies != null && usedFamilies.contains(unit.familyId());
            PracticeMatchType matchType = null;
            List<String> terms = List.of();
            if (chapter > 0 && unit.declaredChapterNumbers().contains(chapter)) {
                matchType = PracticeMatchType.CHAPTER_NUMBER;
            } else {
                terms = nameMatcher.matchedTerms(chapterName, unit.stem(), document.relPath());
                if (!terms.isEmpty()) {
                    matchType = PracticeMatchType.CHAPTER_NAME;
                }
            }
            if (matchType == null) {
                continue;
            }
            result.add(new Candidate(unit, document, matchType, terms, used));
        }
        result.sort(Comparator
                .comparing(Candidate::usedInTask)
                .thenComparing(candidate -> candidate.matchType() == PracticeMatchType.CHAPTER_NUMBER
                        ? 0 : 1)
                .thenComparing(candidate -> candidate.unit().sourceRole() == BankCategory.EXAM
                        ? 0 : 1)
                .thenComparing(candidate -> candidate.document().relPath())
                .thenComparingInt(candidate -> candidate.unit().ordinal())
                .thenComparing(candidate -> candidate.unit().familyId())
                .thenComparing(candidate -> candidate.unit().unitId()));
        List<Candidate> deduplicated = new ArrayList<>();
        Set<String> families = new java.util.LinkedHashSet<>();
        for (Candidate candidate : result) {
            if (families.add(candidate.unit().familyId())) {
                deduplicated.add(candidate);
            }
        }
        return deduplicated;
    }
}