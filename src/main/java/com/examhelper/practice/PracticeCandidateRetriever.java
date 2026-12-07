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
        return retrieve(chapterName, List.of(), units, documents, usedFamilies);
    }

    public List<Candidate> retrieve(String chapterName, List<String> chapterKeywords,
                                    List<QuestionUnit> units, Map<String, DocumentRow> documents,
                                    Set<String> usedFamilies) {
        List<Candidate> result = new ArrayList<>();
        int chapter = chapterNumbers.parse(chapterName);
        List<String> safeKeywords = chapterKeywords == null ? List.of() : chapterKeywords;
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
                List<String> nameTerms = nameMatcher.matchedTerms(chapterName, unit.stem(),
                        document.relPath());
                boolean allowTopicKeywords = !safeKeywords.isEmpty()
                        && (unit.declaredChapterNumbers().isEmpty() || chapter <= 0);
                List<String> topicTerms = allowTopicKeywords
                        ? nameMatcher.matchKeywords(safeKeywords, searchableTexts(unit))
                        : List.of();
                if (!nameTerms.isEmpty()) {
                    matchType = PracticeMatchType.CHAPTER_NAME;
                    terms = topicTerms.isEmpty() ? nameTerms
                            : ChapterNameMatcher.mergeNonSubsumed(nameTerms, topicTerms);
                } else if (!topicTerms.isEmpty()) {
                    matchType = PracticeMatchType.TOPIC_KEYWORD;
                    terms = topicTerms;
                }
            }
            if (matchType == null) {
                continue;
            }
            result.add(new Candidate(unit, document, matchType, terms, used));
        }
        result.sort(Comparator
                .comparing(Candidate::usedInTask)
                .thenComparingInt(candidate -> matchTypeRank(candidate.matchType()))
                .thenComparing(Comparator.comparingInt(
                        (Candidate candidate) -> candidate.matchedTerms().size()).reversed())
                .thenComparing(Comparator.comparingInt(
                        (Candidate candidate) -> matchedCharLength(candidate.matchedTerms())).reversed())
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

    private static String[] searchableTexts(QuestionUnit unit) {
        String body = (unit.fullText() == null || unit.fullText().isBlank())
                ? unit.stem() : unit.fullText();
        return new String[]{body, unit.answerText(), unit.analysisText()};
    }

    private static int matchTypeRank(PracticeMatchType matchType) {
        if (matchType == null) {
            return 3;
        }
        return switch (matchType) {
            case CHAPTER_NUMBER -> 0;
            case CHAPTER_NAME -> 1;
            case TOPIC_KEYWORD -> 2;
        };
    }

    private static int matchedCharLength(List<String> terms) {
        int total = 0;
        if (terms != null) {
            for (String term : terms) {
                total += term == null ? 0 : term.length();
            }
        }
        return total;
    }
}