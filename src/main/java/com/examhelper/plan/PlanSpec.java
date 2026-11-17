package com.examhelper.plan;

import com.examhelper.model.DomainEnums.PracticeMode;
import com.examhelper.model.Models.PracticeRequirement;
import java.util.Set;

/** 需求范围解析结果：章节索引为 1-based；空集合表示全部章节。 */
public record PlanSpec(
        Set<Integer> chapterIndexes,
        Set<Integer> detailIndexes,
        String depth,
        int practiceTotal,
        int practicePerChapter,
        boolean formulaOnly,
        String raw,
        PracticeMode practiceMode,
        Long practiceTarget,
        Long practiceMinimum,
        Long practiceMaximum,
        boolean practicePerChapterScope
) {
    public PlanSpec(Set<Integer> chapterIndexes, Set<Integer> detailIndexes, String depth,
                    int practiceTotal, int practicePerChapter, boolean formulaOnly, String raw) {
        this(chapterIndexes, detailIndexes, depth, practiceTotal, practicePerChapter, formulaOnly,
                raw, inferMode(practiceTotal, practicePerChapter, formulaOnly),
                exactTarget(practiceTotal, practicePerChapter), minimum(practiceTotal, practicePerChapter),
                null, practicePerChapter > 0);
    }

    public boolean needPractice() {
        if (practiceMode != null && practiceMode != PracticeMode.NONE) {
            return true;
        }
        return practiceTotal > 0 || practicePerChapter > 0;
    }

    public PracticeRequirement requirementFor(int allocatedCount) {
        long count = Math.max(0, allocatedCount);
        if (formulaOnly || practiceMode == null || practiceMode == PracticeMode.NONE) {
            return PracticeRequirement.none();
        }
        return switch (practiceMode) {
            case EXACT -> PracticeRequirement.exact(count);
            case AT_LEAST -> PracticeRequirement.atLeast(count);
            case AT_MOST -> PracticeRequirement.atMost(count);
            case NONE -> PracticeRequirement.none();
        };
    }

    public boolean includes(int oneBasedChapter) {
        return chapterIndexes == null || chapterIndexes.isEmpty()
                || chapterIndexes.contains(oneBasedChapter);
    }

    public boolean allChapters() {
        return chapterIndexes == null || chapterIndexes.isEmpty();
    }

    private static PracticeMode inferMode(int total, int perChapter, boolean formulaOnly) {
        if (formulaOnly || (total <= 0 && perChapter <= 0)) {
            return PracticeMode.NONE;
        }
        return PracticeMode.EXACT;
    }

    private static Long exactTarget(int total, int perChapter) {
        if (perChapter > 0) {
            return (long) perChapter;
        }
        return total > 0 ? (long) total : null;
    }

    private static Long minimum(int total, int perChapter) {
        return perChapter > 0 ? (long) perChapter : (total > 0 ? (long) total : 0L);
    }
}