package com.examhelper.plan;

import java.util.Set;

/**
 * 生成页结构化控件：章节、统一深度、练习总题量、输出语言。
 * chapterNames 是执行目录的稳定标识（与 KnowledgeMap.buildReview 的章名一致），
 * 章号只用于自然语言匹配与展示；chaptersExplicit 区分「未传」与「显式全选/空选」。
 */
public record PlanControls(Set<Integer> chapterIndexes, Set<String> chapterNames, String depth,
                           Integer practiceTotal, boolean chaptersExplicit, String language) {

    public static final PlanControls NONE = new PlanControls(null, null, null, null, false, null);

    /** 兼容未传语言参数的调用。 */
    public PlanControls(Set<Integer> chapterIndexes, Set<String> chapterNames, String depth,
                        Integer practiceTotal, boolean chaptersExplicit) {
        this(chapterIndexes, chapterNames, depth, practiceTotal, chaptersExplicit, null);
    }

    /** 兼容只有章号的调用；显式性由章号字段是否为空推断。 */
    public PlanControls(Set<Integer> chapterIndexes, String depth, Integer practiceTotal) {
        this(chapterIndexes, null, depth, practiceTotal, chapterIndexes != null, null);
    }

    public boolean isEmpty() {
        return !chaptersExplicit && (depth == null || depth.isBlank()) && practiceTotal == null
                && (language == null || language.isBlank());
    }

    public boolean hasChapterSelection() {
        return chapterNames != null && !chapterNames.isEmpty();
    }

    public boolean emptyChapterSelection() {
        return chaptersExplicit && !hasChapterSelection()
                && (chapterIndexes == null || chapterIndexes.isEmpty());
    }
}