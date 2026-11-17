package com.examhelper.plan;

import com.examhelper.model.DomainEnums.PracticeMode;
import com.examhelper.model.Models.PracticeRequirement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class PracticePlanner {

    public Map<String, PracticeRequirement> plan(PlanSpec spec, List<String> chapters,
                                                 java.util.function.IntPredicate detailNumbers) {
        Map<String, PracticeRequirement> result = new LinkedHashMap<>();
        if (spec == null || chapters == null || chapters.isEmpty() || !spec.needPractice()) {
            return result;
        }
        if (spec.practicePerChapterScope()) {
            for (String chapter : chapters) {
                result.put(chapter, requirementForChapter(spec));
            }
            return result;
        }
        long count = switch (spec.practiceMode()) {
            case EXACT -> spec.practiceTarget() == null ? 0 : spec.practiceTarget();
            case AT_LEAST -> spec.practiceMinimum() == null ? 0 : spec.practiceMinimum();
            case AT_MOST -> spec.practiceMaximum() == null ? 0 : spec.practiceMaximum();
            case NONE -> 0;
        };
        if (count <= 0) {
            return result;
        }
        long base = count / chapters.size();
        int remainder = (int) (count % chapters.size());
        List<String> order = new ArrayList<>(chapters);
        order.sort(Comparator.comparingInt(chapter -> detailNumbers != null
                && detailNumbers.test(chapterNumber(chapter)) ? 0 : 1));
        Map<String, Long> allocated = new LinkedHashMap<>();
        for (int i = 0; i < order.size(); i++) {
            long value = Math.addExact(base, i < remainder ? 1 : 0);
            allocated.put(order.get(i), value);
        }
        for (String chapter : chapters) {
            long value = allocated.getOrDefault(chapter, 0L);
            result.put(chapter, switch (spec.practiceMode()) {
                case EXACT -> value <= 0 ? PracticeRequirement.none()
                        : PracticeRequirement.exact(value);
                case AT_LEAST -> PracticeRequirement.atLeast(value);
                case AT_MOST -> value <= 0 ? PracticeRequirement.none()
                        : PracticeRequirement.atMost(value);
                case NONE -> PracticeRequirement.none();
            });
        }
        return result;
    }

    private static PracticeRequirement requirementForChapter(PlanSpec spec) {
        return switch (spec.practiceMode()) {
            case EXACT -> PracticeRequirement.exact(spec.practiceTarget() == null
                    ? 0 : spec.practiceTarget());
            case AT_LEAST -> PracticeRequirement.atLeast(spec.practiceMinimum() == null
                    ? 0 : spec.practiceMinimum());
            case AT_MOST -> spec.practiceMaximum() == null ? PracticeRequirement.none()
                    : PracticeRequirement.atMost(spec.practiceMaximum());
            case NONE -> PracticeRequirement.none();
        };
    }

    private static int chapterNumber(String chapter) {
        try {
            return new com.examhelper.practice.ChapterNumberParser().parse(chapter);
        } catch (RuntimeException e) {
            return 0;
        }
    }
}