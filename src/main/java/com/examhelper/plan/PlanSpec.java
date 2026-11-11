package com.examhelper.plan;

import java.util.Set;

/** 需求范围解析结果：章节索引为 1-based；空集合表示全部章节。 */
public record PlanSpec(
        Set<Integer> chapterIndexes,
        String depth,
        boolean needPractice,
        boolean formulaOnly,
        String raw
) {
    public boolean includes(int oneBasedChapter) {
        return chapterIndexes == null || chapterIndexes.isEmpty()
                || chapterIndexes.contains(oneBasedChapter);
    }

    public boolean allChapters() {
        return chapterIndexes == null || chapterIndexes.isEmpty();
    }
}