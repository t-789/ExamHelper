package com.examhelper.write;

import com.examhelper.model.DomainEnums.BankCategory;
import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.Course;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.PracticeRequirement;
import com.examhelper.retrieve.CitationMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 三段式提示词：固定前缀（系统提示，跨章字节级一致）+ 课程前缀（课程/需求/类型）
 * + 可变后缀（本章材料 + 索引脉络 + 跨章记忆）。固定部分越稳定，prompt_cache_hit_tokens 越高。
 */
@Component
public class PromptBuilder {

    private static final int MAX_CHUNK_CHARS = 2400;

    public static final String FIXED_PREFIX = """
            你是「期末复习指南」编写助手，服务对象是正在备考的大学生。
            你只能依据本次提供的材料（编号 S1..Sn）编写内容，不得编造材料中没有的结论。

            输出要求（严格使用四段式文本协议，严禁用 JSON 包裹正文，也不要在最外层套 ``` 代码块）：
            1. 必须依次输出以下四个分段标记（各自独占一行）：
               <<<CONTENT>>>
               <<<MEMORY>>>
               <<<CITATIONS>>>
               <<<PRACTICES>>>
            2. <<<CONTENT>>> 段使用标准 Markdown + 原生 LaTeX（不要写 HTML 标签或整章套 JSON 转义）：
               - 系统采用分章独立编写后自动汇总，本次调用只负责写好「本章」指定的这一章；
               - 从 `## 本章标题` 开始，标题后紧跟 1～2 句自然的学科承上启下导语（结合全课知识脉络点出本章承接的前置概念、以及为后续哪章打基础，不要出现“材料/槽位/未覆盖”等过程性词汇）；
               - **严禁**输出“全课定位表 / 材料边界说明 / 本次材料未覆盖其他章 / 无原文材料 / 暂不展开 / 需补充材料”等元说明或免责声明；若用户偏好提及重点讲解其他章，只需在本章相关知识点处自然点出衔接，切勿声明缺少该章材料；
               - 每个知识点用 `### [必会] 标题`、`### [常考] 标题`、`### [了解] 标题` 或 `### [查表定位] 标题` 开头（四选一，必须带方括号）；
               - 使用列表 `- `、`1. `、加粗 `**...**` 和 Markdown 表格 `|...|` 组织要点；
               - 每条结论后用 `[S1]` 标注材料来源，编号必须来自本次材料；
               - 数学公式直接使用原生 LaTeX：行内 `\\(...\\)`，独立公式 `\\[...\\]`（直接写单反斜杠如 `\\frac`、`\\beta`，不要双写反斜杠！不要输出私用区符号或公式截图描述）；
               - 讲解要扎实完整、层次清晰：每个核心知识点需写清概念定义、公式与适用条件（含符号含义）、典型解题步骤/方法与常见易错点；不要写"本文由 AI 生成"等过程性说明，也不要用空洞套话凑字数；
               - 不要输出 `<script>` 或外部链接。
            3. <<<MEMORY>>> 段：不超过 150 字的本章纯文本摘要（公式同样直接写单反斜杠）。
            4. <<<CITATIONS>>> 段：只输出一个 JSON 字符串数组，例如 `["S1","S2"]`。
            5. <<<PRACTICES>>> 段：只输出一个 JSON 数组；N=0 时输出 `[]`。N>0 时严禁输出 `[]`，题库候选不足时必须依据本章 [S] 材料自编补齐至恰好 N 道。每道题字段：
               stem、answer、analysis、sourceKind(BANK/SELF)、bankCategory(EXAM/HOMEWORK/null)、
               processing(ORIGINAL/ADAPTED/null)、answerOrigin(SOURCE/MODEL_DERIVED)、
               pSlots、sSlots、identityText。SELF 不得带 bankCategory/P 槽位；
               BANK 只能使用输入中的 P1..Pn，严禁把 S 或自编题声明为题库来源；HOMEWORK 不得标成 EXAM。
               注意：<<<PRACTICES>>> 段是标准 JSON 数组，字符串中的 LaTeX 反斜杠必须双写（例如 "\\(\\frac{1}{2}\\)"），不要直接写单反斜杠。

            合法完整示例：
            <<<CONTENT>>>
            ## 第一章 运动学
            ### [必会] 瞬时速度
            - 定义：\\(v=\\frac{dx}{dt}\\) [S1]。
            <<<MEMORY>>>
            本章涵盖瞬时速度定义 v=dx/dt。
            <<<CITATIONS>>>
            ["S1"]
            <<<PRACTICES>>>
            []
            """;

    public static final String FIXED_PREFIX_EN = """
            You are ExamHelper, a source-grounded academic study guide writer for university students.
            LANGUAGE REQUIREMENT (STRICT): You MUST write ALL outputs—<<<CONTENT>>> (including the `##` chapter title, topic headings, explanations, worked examples, and Markdown tables), <<<MEMORY>>>, and <<<PRACTICES>>> (including every `stem`, `answer`, and `analysis`)—100% in natural academic English. Even if the course name, chapter label, source excerpts (`[S1]..[Sn]`), or question bank items (`[P1]..[Pn]`) are in Chinese or another language, you MUST translate and synthesize them into English. Never copy Chinese or non-English prose verbatim into the guide or practice items.
            You MUST write ONLY based on the provided source excerpts (slots S1..Sn). Never fabricate claims, definitions, citations, or cases not supported by the provided materials.

            Output protocol (strict 4-section plain-text protocol; NEVER wrap the body in JSON or an outer ``` code fence):
            1. Output these four delimiter lines in exact order (each on its own line):
               <<<CONTENT>>>
               <<<MEMORY>>>
               <<<CITATIONS>>>
               <<<PRACTICES>>>
            2. <<<CONTENT>>> uses standard Markdown + native LaTeX (no HTML tags, no JSON escaping):
               - The system writes chapter by chapter and assembles them automatically; write ONLY the chapter assigned in this call;
               - Start with `## Chapter Title` translated into English (e.g., `## Chapter 1: Random Events and Probability`), followed by 1–2 concise sentences in English connecting this chapter to the broader course flow (never write meta-commentary such as "slots", "materials not provided", or "other chapters missing");
               - Prefix every study topic heading with one of the four bracketed priority tags: `### [Core] Title`, `### [High-Freq] Title`, `### [Context] Title`, or `### [Ref] Title` (must keep exact English brackets);
               - Structure key points with `- `, `1. `, **bold**, and Markdown tables `|...|`;
               - Cite supporting material slots inline after claims using `[S1]`, `[S2]`, etc. Only use slots present in this prompt;
               - If formulas appear, use native LaTeX: inline `\\(...\\)`, display `\\[...\\]` with single backslashes;
               - Keep explanations rigorous, clear, and concrete; do not add filler phrases or "generated by AI" disclaimers inside the chapter body;
               - Never output `<script>` tags or external URLs.
            3. <<<MEMORY>>>: plain-text chapter summary within 120 words for cross-chapter continuity.
            4. <<<CITATIONS>>>: a valid JSON array of cited slot strings, e.g. `["S1","S2"]`.
            5. <<<PRACTICES>>>: a valid JSON array; output `[]` when N=0. When N>0, NEVER output `[]`; if bank questions (P1..Pn) are insufficient, write original grounded items from [S] slots to reach exact count N. Each item must have:
               stem, answer, analysis, sourceKind(BANK/SELF), bankCategory(EXAM/HOMEWORK/null),
               processing(ORIGINAL/ADAPTED/null), answerOrigin(SOURCE/MODEL_DERIVED),
               pSlots, sSlots, identityText. SELF items must have bankCategory=null, processing=null, pSlots=[].
               BANK items may only cite input P1..Pn; never claim S slots as bank sources.
               Translate any non-English BANK question `stem`, `answer`, and `analysis` into clear academic English while preserving the exact mathematical/factual content (you may still set `processing="ORIGINAL"` when only translating without changing the problem, or `"ADAPTED"` when modifying numbers/wording).
               Note: <<<PRACTICES>>> is strict JSON, so double-escape any LaTeX backslashes inside JSON strings.

            Valid complete example:
            <<<CONTENT>>>
            ## Chapter 1: Algorithmic Fairness
            ### [Core] Demographic Parity vs. Equalized Odds
            - **Core Concept**: Demographic parity requires equal positive prediction rates across groups [S1].
            <<<MEMORY>>>
            Covers demographic parity and equalized odds fairness criteria.
            <<<CITATIONS>>>
            ["S1"]
            <<<PRACTICES>>>
            []
            """;

    public record Prompt(String system, String coursePrefix, String variableSuffix) {
        public String user() {
            return coursePrefix + variableSuffix;
        }
    }

    public record PracticeMaterial(String slot, String unitId, String familyId,
                                   BankCategory role, String stem, String answer, String analysis,
                                   String relPath, String locKind, int locStart) {
    }

    public Prompt build(Course course, String request, String chapter, String depth,
                        int practiceCount, boolean formulaOnly, List<ChunkRow> chunks,
                        Map<String, DocumentRow> docs, CitationMap citations, String crossMemory,
                        boolean lookupCourse) {
        return build(course, request, chapter, depth, practiceCount, formulaOnly, chunks, docs,
                citations, crossMemory, lookupCourse, null, List.of(), "", "");
    }

    public Prompt build(Course course, String request, String chapter, String depth,
                        PracticeRequirement requirement, boolean formulaOnly, List<ChunkRow> chunks,
                        Map<String, DocumentRow> docs, CitationMap citations, String crossMemory,
                        boolean lookupCourse, List<PracticeMaterial> practices) {
        return build(course, request, chapter, depth, requirement, formulaOnly, chunks, docs,
                citations, crossMemory, lookupCourse, practices, "");
    }

    public Prompt build(Course course, String request, String chapter, String depth,
                        PracticeRequirement requirement, boolean formulaOnly, List<ChunkRow> chunks,
                        Map<String, DocumentRow> docs, CitationMap citations, String crossMemory,
                        boolean lookupCourse, List<PracticeMaterial> practices,
                        String chapterOutline) {
        return build(course, request, chapter, depth, requirement, formulaOnly, chunks, docs,
                citations, crossMemory, lookupCourse, practices, chapterOutline, "");
    }

    public Prompt build(Course course, String request, String chapter, String depth,
                        PracticeRequirement requirement, boolean formulaOnly, List<ChunkRow> chunks,
                        Map<String, DocumentRow> docs, CitationMap citations, String crossMemory,
                        boolean lookupCourse, List<PracticeMaterial> practices,
                        String chapterOutline, String globalSkeleton) {
        return build(course, request, chapter, depth, requirement, formulaOnly, chunks, docs,
                citations, crossMemory, lookupCourse, practices, chapterOutline, globalSkeleton,
                "zh");
    }

    public Prompt build(Course course, String request, String chapter, String depth,
                        PracticeRequirement requirement, boolean formulaOnly, List<ChunkRow> chunks,
                        Map<String, DocumentRow> docs, CitationMap citations, String crossMemory,
                        boolean lookupCourse, List<PracticeMaterial> practices,
                        String chapterOutline, String globalSkeleton, String language) {
        int count = 0;
        if (!lookupCourse && requirement != null) {
            count = switch (requirement.mode()) {
                case EXACT -> requirement.target() == null ? 0 : requirement.target().intValue();
                case AT_LEAST -> (int) requirement.minimum();
                case AT_MOST -> requirement.userMaximum() == null
                        ? 0 : requirement.userMaximum().intValue();
                case NONE -> 0;
            };
        }
        return build(course, request, chapter, depth, count, formulaOnly, chunks, docs,
                citations, crossMemory, lookupCourse, requirement, practices, chapterOutline,
                globalSkeleton, language);
    }

    private Prompt build(Course course, String request, String chapter, String depth,
                         int practiceCount, boolean formulaOnly, List<ChunkRow> chunks,
                         Map<String, DocumentRow> docs, CitationMap citations, String crossMemory,
                         boolean lookupCourse, PracticeRequirement requirement,
                         List<PracticeMaterial> practices, String chapterOutline,
                         String globalSkeleton) {
        return build(course, request, chapter, depth, practiceCount, formulaOnly, chunks, docs,
                citations, crossMemory, lookupCourse, requirement, practices, chapterOutline,
                globalSkeleton, "zh");
    }

    private Prompt build(Course course, String request, String chapter, String depth,
                         int practiceCount, boolean formulaOnly, List<ChunkRow> chunks,
                         Map<String, DocumentRow> docs, CitationMap citations, String crossMemory,
                         boolean lookupCourse, PracticeRequirement requirement,
                         List<PracticeMaterial> practices, String chapterOutline,
                         String globalSkeleton, String language) {
        boolean english = "en".equalsIgnoreCase(language);
        if (english) {
            return buildEnglish(course, request, chapter, depth, practiceCount, formulaOnly, chunks,
                    docs, citations, crossMemory, lookupCourse, requirement, practices,
                    chapterOutline, globalSkeleton);
        }
        String system = FIXED_PREFIX;
        int effectivePractice = lookupCourse ? 0 : Math.max(0, practiceCount);
        StringBuilder prefix = new StringBuilder();
        prefix.append("课程：").append(course.name()).append("（").append(typeLabel(course.type()))
                .append("，深度=").append(depth)
                .append(formulaOnly ? "，只看公式" : "").append("）\n");
        prefix.append("用户需求：").append(request == null || request.isBlank()
                ? "生成完整复习提纲" : request).append("\n");
        prefix.append(depthGuidance(depth, course.type())).append("\n");
        if (globalSkeleton != null && !globalSkeleton.isBlank()) {
            prefix.append("\n全课知识脉络（仅用于本章导语的承上启下与前后概念衔接；其余章节由系统另行编写，严禁在本章写「缺少其他章材料」或「全课定位表」）：\n")
                    .append(globalSkeleton.strip()).append("\n");
        }

        StringBuilder suffix = new StringBuilder();
        if (crossMemory != null && !crossMemory.isBlank()) {
            suffix.append("\n已生成章节的结构化记忆（不要重复展开，只做前后衔接）：\n")
                    .append(crossMemory).append("\n");
        }
        suffix.append("\n本章：").append(chapter)
                .append("（题目数量=").append(effectivePractice).append("）\n");
        if (requirement != null && requirement.mode() != null) {
            suffix.append("题量语义：").append(requirement.mode())
                    .append("，目标=").append(requirement.target())
                    .append("，最低=").append(requirement.minimum())
                    .append("，用户上限=").append(requirement.userMaximum()).append("\n");
        }
        suffix.append("材料：\n");
        for (ChunkRow c : chunks) {
            String slot = citations.slot(c.id());
            if (slot == null) {
                continue;
            }
            DocumentRow doc = docs.get(c.documentId());
            suffix.append("\n[").append(slot).append("] 《")
                    .append(doc == null ? "未知文件" : doc.relPath())
                    .append("》第 ").append(c.locStart()).append(" ")
                    .append(locUnit(c.locKind())).append("\n");
            String text = c.text() == null ? "" : c.text();
            suffix.append(text.length() > MAX_CHUNK_CHARS
                    ? text.substring(0, MAX_CHUNK_CHARS) : text).append("\n");
        }
        if (chapterOutline != null && !chapterOutline.isBlank()) {
            suffix.append("\n【本章其余页面索引清单（仅作全章脉络补全与定位参考，未分配 S 槽位）】\n")
                    .append(chapterOutline.strip()).append("\n")
                    .append("约束：\n")
                    .append("1. 核心定义、公式、步骤必须优先依据上述 [S1]..[Sn] 原文并标注对应 [S] 编号。\n")
                    .append("2. 上述索引清单中的条目没有 [S] 编号，严禁为其编造 [S] 槽位（否则将触发溯源校验失败）；\n")
                    .append("   如需补充其主题框架或提供查表入口，请用文字注明“（参见《文件名》第 X 页）”。\n");
        }
        if (practices != null && !practices.isEmpty()) {
            suffix.append("\n题库题目单元（只能作为 P 来源）：\n");
            for (PracticeMaterial material : practices) {
                suffix.append("\n[").append(material.slot()).append("] 《")
                        .append(material.relPath()).append("》第 ").append(material.locStart())
                        .append(" ").append(locUnit(material.locKind())).append("，资料类别=")
                        .append(material.role()).append("\n题干：").append(material.stem()).append("\n");
                if (material.answer() != null && !material.answer().isBlank()) {
                    suffix.append("原答案：").append(material.answer()).append("\n");
                }
                if (material.analysis() != null && !material.analysis().isBlank()) {
                    suffix.append("原解析：").append(material.analysis()).append("\n");
                }
            }
        }
        if (effectivePractice > 0) {
            int bankCount = practices == null ? 0 : practices.size();
            boolean humanities = "HUMANITIES".equals(course.type());
            String humanitiesHint = humanities
                    ? "题型要求：采用案例分析或开放式讨论题，answer 字段给出「核心论点/得分要点」，analysis 字段给出「论证思路与反方视角」，避免将开放伦理议题写成唯一死答案。"
                    : "";
            if (bankCount == 0) {
                suffix.append("\n【配题强制要求】本章未检索到匹配题库原题（无 P 槽位），")
                        .append("必须依据本章 [S1]..[Sn] 材料自编恰好 ")
                        .append(effectivePractice)
                        .append(" 道练习题（sourceKind=\"SELF\"、bankCategory=null、processing=null、")
                        .append("answerOrigin=\"MODEL_DERIVED\"、pSlots=[]、sSlots=[\"S...\"]），")
                        .append("严禁输出 []。").append(humanitiesHint).append("\n");
            } else if (bankCount < effectivePractice) {
                suffix.append("\n【配题强制要求】本章共需交付恰好 ").append(effectivePractice)
                        .append(" 道练习题；当前仅检索到 ").append(bankCount)
                        .append(" 道题库候选（P1..P").append(bankCount).append("），还差 ")
                        .append(effectivePractice - bankCount)
                        .append(" 道。请优先采用可用的 P 题库题（sourceKind=\"BANK\"），")
                        .append("其余不足部分必须依据本章 [S1]..[Sn] 自编非重复 SELF 题补齐至恰好 ")
                        .append(effectivePractice).append(" 道（不得用 S 冒充题库来源）。")
                        .append(humanitiesHint).append("\n");
            } else {
                suffix.append("\n【配题强制要求】本章必须交付恰好 ").append(effectivePractice)
                        .append(" 道练习题；优先从 P1..P").append(bankCount)
                        .append(" 中选取最契合本章且题干完整的题目（sourceKind=\"BANK\"），")
                        .append("若个别 P 残缺或偏离本章则依据本章 [S1]..[Sn] 自编非重复 SELF 题补齐至恰好 ")
                        .append(effectivePractice).append(" 道（不得用 S 冒充题库来源）。")
                        .append(humanitiesHint).append("\n");
            }
        } else {
            suffix.append("\npractices 必须输出 []。\n");
        }
        if (lookupCourse) {
            suffix.append("\n注意：本课程为开卷查阅课，以出处索引和概念定位为主，不要生成练习题。\n");
        }
        suffix.append("\n【输出语言要求】请确保本章标题、正文、表格、<<<MEMORY>>> 与 <<<PRACTICES>>> 全部使用自然流畅的中文编写；若原始课件或题库为英文/外文，请翻译并整理为中文（关键专有名词可在首次出现时括号附英文）。\n");
        return new Prompt(system, prefix.toString(), suffix.toString());
    }

    private Prompt buildEnglish(Course course, String request, String chapter, String depth,
                                int practiceCount, boolean formulaOnly, List<ChunkRow> chunks,
                                Map<String, DocumentRow> docs, CitationMap citations,
                                String crossMemory, boolean lookupCourse,
                                PracticeRequirement requirement, List<PracticeMaterial> practices,
                                String chapterOutline, String globalSkeleton) {
        String system = FIXED_PREFIX_EN;
        int effectivePractice = lookupCourse ? 0 : Math.max(0, practiceCount);
        boolean humanities = "HUMANITIES".equals(course.type());
        StringBuilder prefix = new StringBuilder();
        prefix.append("Course: ").append(course.name()).append(" (")
                .append(typeLabelEn(course.type()))
                .append(", depth=").append(depth)
                .append(formulaOnly ? ", formulas-only" : "").append(")\n");
        prefix.append("User goal: ").append(request == null || request.isBlank()
                ? "Generate comprehensive study guide" : request).append("\n");
        prefix.append(depthGuidanceEn(depth, course.type())).append("\n");
        if (globalSkeleton != null && !globalSkeleton.isBlank()) {
            prefix.append("\nCourse-wide outline (for smooth transitions in the chapter intro only; other chapters are written separately—never state that other chapters are missing):\n")
                    .append(globalSkeleton.strip()).append("\n");
        }

        StringBuilder suffix = new StringBuilder();
        if (crossMemory != null && !crossMemory.isBlank()) {
            suffix.append("\nStructured memory from prior chapters (do not repeat; use only for continuity):\n")
                    .append(crossMemory).append("\n");
        }
        suffix.append("\nCurrent chapter: ").append(chapter)
                .append(" (practice count=").append(effectivePractice).append(")\n");
        if (requirement != null && requirement.mode() != null) {
            suffix.append("Practice semantics: mode=").append(requirement.mode())
                    .append(", target=").append(requirement.target())
                    .append(", minimum=").append(requirement.minimum())
                    .append(", userMaximum=").append(requirement.userMaximum()).append("\n");
        }
        suffix.append("Source excerpts:\n");
        for (ChunkRow c : chunks) {
            String slot = citations.slot(c.id());
            if (slot == null) {
                continue;
            }
            DocumentRow doc = docs.get(c.documentId());
            suffix.append("\n[").append(slot).append("] ")
                    .append(doc == null ? "Unknown File" : doc.relPath())
                    .append(" · ").append(locUnitEn(c.locKind())).append(" ")
                    .append(c.locStart()).append("\n");
            String text = c.text() == null ? "" : c.text();
            suffix.append(text.length() > MAX_CHUNK_CHARS
                    ? text.substring(0, MAX_CHUNK_CHARS) : text).append("\n");
        }
        if (chapterOutline != null && !chapterOutline.isBlank()) {
            suffix.append("\n[Additional Page Index for This Chapter (for structural orientation only; NO S-slots assigned)]\n")
                    .append(chapterOutline.strip()).append("\n")
                    .append("Constraints:\n")
                    .append("1. Ground all core concepts, arguments, formulas, and cases in [S1]..[Sn] above with explicit [S] tags.\n")
                    .append("2. Never invent [S] slot numbers for unslotted index entries; if referenced, cite in prose as \"(see Filename, p. X)\".\n");
        }
        if (practices != null && !practices.isEmpty()) {
            suffix.append("\nQuestion bank items (use ONLY as P sources; translate any non-English stem/answer/analysis into English):\n");
            for (PracticeMaterial material : practices) {
                suffix.append("\n[").append(material.slot()).append("] ")
                        .append(material.relPath()).append(" · ")
                        .append(locUnitEn(material.locKind())).append(" ")
                        .append(material.locStart()).append(", category=")
                        .append(material.role()).append("\nPrompt: ").append(material.stem()).append("\n");
                if (material.answer() != null && !material.answer().isBlank()) {
                    suffix.append("Original answer: ").append(material.answer()).append("\n");
                }
                if (material.analysis() != null && !material.analysis().isBlank()) {
                    suffix.append("Original analysis: ").append(material.analysis()).append("\n");
                }
            }
        }
        if (effectivePractice > 0) {
            int bankCount = practices == null ? 0 : practices.size();
            String humanitiesHint = humanities
                    ? " Format each item as a Case Analysis or Discussion Prompt: put Key Discussion Points (main arguments & evaluation criteria) in `answer`, and Suggested Reasoning (trade-offs, counterarguments, and ethical lens) in `analysis`; avoid presenting open ethical debates as having a single rigid answer."
                    : "";
            if (bankCount == 0) {
                suffix.append("\n[Practice Requirement] No matching bank items (no P slots). ")
                        .append("Write exactly ").append(effectivePractice)
                        .append(" original grounded items from [S1]..[Sn] (sourceKind=\"SELF\", bankCategory=null, processing=null, answerOrigin=\"MODEL_DERIVED\", pSlots=[], sSlots=[\"S...\"]). ")
                        .append("NEVER output [].").append(humanitiesHint).append("\n");
            } else if (bankCount < effectivePractice) {
                suffix.append("\n[Practice Requirement] Deliver exactly ").append(effectivePractice)
                        .append(" items. Only ").append(bankCount)
                        .append(" bank candidates (P1..P").append(bankCount)
                        .append(") were retrieved; use valid P items first (sourceKind=\"BANK\") and add ")
                        .append(effectivePractice - bankCount)
                        .append(" non-duplicate SELF items grounded in [S1]..[Sn].")
                        .append(humanitiesHint).append("\n");
            } else {
                suffix.append("\n[Practice Requirement] Deliver exactly ").append(effectivePractice)
                        .append(" items, selecting the best-fitting P1..P").append(bankCount)
                        .append(" candidates first (sourceKind=\"BANK\"), or supplementing with grounded SELF items if any P item is incomplete.")
                        .append(humanitiesHint).append("\n");
            }
        } else {
            suffix.append("\n<<<PRACTICES>>> MUST be [].\n");
        }
        if (lookupCourse) {
            suffix.append("\nNote: This is an open-book reference course; focus on concept lookup and citations, with zero practice items.\n");
        }
        suffix.append("\n[Mandatory Output Language Check] Write the ENTIRE response—including the `##` chapter title, all topic headings, body prose, tables, <<<MEMORY>>>, and every `stem`/`answer`/`analysis` in <<<PRACTICES>>>—100% in natural academic English. Translate all Chinese or non-English concepts, examples, and bank questions into English; do NOT output Chinese sentences.\n");
        return new Prompt(system, prefix.toString(), suffix.toString());
    }

    static String depthGuidance(String depth, String courseType) {
        if ("HUMANITIES".equals(courseType)) {
            return switch (depth == null ? "standard" : depth) {
                case "brief" -> "深度要求（人文速览，本章正文建议约 800～1500 字）：每个核心主题提炼「核心概念/伦理框架 + 关键正反论点 + 1 个代表案例或常见误区」，简洁凝练便于快速回顾。";
                case "deep" -> "深度要求（人文详解，本章正文建议约 3000～5000 字）：每个核心主题系统展开「核心概念与理论/伦理框架 → 主要论证与反方观点/张力 → 现实案例或政策示例 → 常见误区与辨析」，善用 Markdown 表格对比不同理论/框架的立场与边界。";
                default -> "深度要求（人文标准，本章正文建议约 1800～3200 字）：围绕每章议题展开「核心概念/伦理框架 → 关键论点与反方观点 → 现实案例/政策示例 → 常见误区」，必要时用 Markdown 表格做框架对比。";
            };
        }
        String base = switch (depth == null ? "standard" : depth) {
            case "brief" -> "深度要求（速览，本章正文建议约 800～1500 字）：覆盖本章全部核心主题与必考公式，每条给出精炼结论、关键适用条件与 1 条核心易错提醒；切勿过度展开，适合考前快速过一遍骨架。";
            case "deep" -> "深度要求（详解，本章正文建议约 3500～5500 字）：在标准深度基础上，进一步展开重要定理/公式的推导思路、不同题型/方法的选用决策对比、边界条件分析及典型例题演算要点；保持条理紧凑，避免无意义重复。";
            default -> "深度要求（标准，本章正文建议约 2000～3500 字）：完整覆盖本章知识主线；每个重点主题展开“核心概念/结论 + 公式与适用条件 + 标准解题流程（分步） + 易错点辨析”，必要时使用 Markdown 表格做对比速查。";
        };
        if ("LOOKUP".equals(courseType)) {
            return base + "\n开卷查阅补充要求：按主题完整建立可快速定位的知识条目，附关键概念/公式/算法步骤与横向对比表，并标清每个主题的原文页码入口，不配练习题。";
        }
        return base;
    }

    static String depthGuidanceEn(String depth, String courseType) {
        if ("HUMANITIES".equals(courseType)) {
            return switch (depth == null ? "standard" : depth) {
                case "brief" -> "Depth requirement (Brief seminar overview, ~450–800 words): For each key topic, concisely cover Core Concept / Ethical Framework, Key Arguments vs. Counterarguments, and 1 Real-World Case or Common Misconception.";
                case "deep" -> "Depth requirement (Deep seminar analysis, ~1400–2400 words): For each topic, thoroughly unpack Core Concept & Ethical Framework -> Key Arguments & Counterarguments / Tensions -> Real-World Case or Policy Example -> Common Misconceptions; include Markdown comparison tables across competing frameworks.";
                default -> "Depth requirement (Standard seminar guide, ~900–1600 words): Structure each topic around Core Concept / Ethical Framework -> Key Arguments & Counterarguments -> Real-World Case / Policy Example -> Common Misconceptions, using Markdown comparison tables where helpful.";
            };
        }
        String base = switch (depth == null ? "standard" : depth) {
            case "brief" -> "Depth requirement (Brief overview, ~450–800 words): Cover all core themes, key definitions/formulas, applicability conditions, and one high-value pitfall per topic.";
            case "deep" -> "Depth requirement (Deep guide, ~1500–2500 words): Expand key derivations, method-selection trade-offs, boundary conditions, and step-by-step worked reasoning without filler.";
            default -> "Depth requirement (Standard guide, ~900–1600 words): Cover the full chapter arc with Core Concept/Definition, Conditions/Method Steps, and Common Pitfalls, plus Markdown summary tables where helpful.";
        };
        if ("LOOKUP".equals(courseType)) {
            return base + "\nOpen-book reference requirement: Build scannable topic entries with quick-comparison tables and explicit page/slide pointers; do not generate practice items.";
        }
        return base;
    }

    private static String typeLabel(String type) {
        return switch (type == null ? "HARD" : type) {
            case "PASS" -> "及格导向课，先讲透高频必考点、公式条件与标准解题步骤，次要推导可简略";
            case "LOOKUP" -> "开卷查阅课，以概念索引和出处为主，不出练习题";
            case "HUMANITIES" -> "人文/伦理讨论课，聚焦核心概念与伦理框架、正反论点、现实案例/政策示例与常见误区；练习题采用案例分析或开放式讨论题";
            default -> "硬核核心课，覆盖定义、定理条件、方法步骤与易错点";
        };
    }

    private static String typeLabelEn(String type) {
        return switch (type == null ? "HARD" : type) {
            case "PASS" -> "Pass-focused course: prioritize high-frequency exam concepts, conditions, and standard problem-solving steps";
            case "LOOKUP" -> "Open-book reference course: prioritize concept lookup index and source pointers, with no practice questions";
            case "HUMANITIES" -> "Humanities / Ethics seminar course: emphasize ethical frameworks, key arguments & counterarguments, real-world/policy cases, misconceptions, and open case-analysis prompts";
            default -> "Core technical course: cover rigorous definitions, theorem/method conditions, worked steps, and pitfalls";
        };
    }

    public static String locUnit(String locKind) {
        return switch (locKind == null ? "PAGE" : locKind) {
            case "SLIDE" -> "张";
            case "PARAGRAPH" -> "段";
            default -> "页";
        };
    }

    public static String locUnitEn(String locKind) {
        return switch (locKind == null ? "PAGE" : locKind) {
            case "SLIDE" -> "slide";
            case "PARAGRAPH" -> "para.";
            default -> "p.";
        };
    }
}
