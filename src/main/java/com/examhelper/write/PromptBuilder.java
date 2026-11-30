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

            输出要求：
            1. 只输出一个 JSON 对象：{"html":"章节内容","memory":"不超过150字的本章摘要","citations":["S1","S2"]}。
            2. html 从 <h2> 开始，使用 <h3>、<p>、<ul>、<li>、<table> 组织内容。
            3. 每个知识点开头放优先级标签：
               <span class="badge must">必会</span>
               <span class="badge often">常考</span>
               <span class="badge know">了解</span>
               <span class="badge lookup">查表定位</span>
            4. 每条结论后用 [S1] 这样的编号标注来源，编号必须来自本次材料。
            5. 讲解要扎实完整、层次清晰：每个核心知识点需写清概念定义、公式与适用条件（含符号含义）、典型解题步骤/方法与常见易错点；不要写"本文由 AI 生成"等过程性说明，也不要用空洞套话凑字数。
            6. 不要输出 <script>、外部链接或 Markdown 代码块。
            7. 数学公式必须用 LaTeX：行内 \\(...\\)，独立公式 \\[...\\]；不要输出私用区符号或公式截图描述。
               输出的是 JSON 文本，所有字符串中的 LaTeX 反斜杠必须写成两个反斜杠，双引号必须转义。
               包括公式定界符和命令（如 frac、beta、theta），不要把命令开头写成 JSON 的换行、退格或制表符转义。
               合法完整示例：{"html":"<h2>运动学</h2><p>\\\\(v=\\\\frac{dx}{dt}\\\\) [S1]</p>","memory":"速度定义","citations":["S1"],"practices":[]}。
            8. JSON 必须同时包含 practices 数组；N=0 时输出 []。每道题字段：
   stem、answer、analysis、sourceKind(BANK/SELF)、bankCategory(EXAM/HOMEWORK/null)、
   processing(ORIGINAL/ADAPTED/null)、answerOrigin(SOURCE/MODEL_DERIVED)、
   pSlots、sSlots、identityText。SELF 不得带 bankCategory/P 槽位。
 9. BANK 只能使用输入中的 P1..Pn，严禁把 S 或自编题声明为题库来源；HOMEWORK 不得标成 EXAM。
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
                citations, crossMemory, lookupCourse, null, List.of(), "");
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
                citations, crossMemory, lookupCourse, requirement, practices, chapterOutline);
    }

    private Prompt build(Course course, String request, String chapter, String depth,
                         int practiceCount, boolean formulaOnly, List<ChunkRow> chunks,
                         Map<String, DocumentRow> docs, CitationMap citations, String crossMemory,
                         boolean lookupCourse, PracticeRequirement requirement,
                         List<PracticeMaterial> practices, String chapterOutline) {
        String system = FIXED_PREFIX;
        int effectivePractice = lookupCourse ? 0 : Math.max(0, practiceCount);
        StringBuilder prefix = new StringBuilder();
        prefix.append("课程：").append(course.name()).append("（").append(typeLabel(course.type()))
                .append("，深度=").append(depth)
                .append("，题目数量=").append(effectivePractice)
                .append(formulaOnly ? "，只看公式" : "").append("）\n");
        prefix.append("用户需求：").append(request == null || request.isBlank()
                ? "生成完整复习提纲" : request).append("\n");
        prefix.append(depthGuidance(depth, course.type())).append("\n");
        if (requirement != null && requirement.mode() != null) {
            prefix.append("题量语义：").append(requirement.mode())
                    .append("，目标=").append(requirement.target())
                    .append("，最低=").append(requirement.minimum())
                    .append("，用户上限=").append(requirement.userMaximum()).append("\n");
        }

        StringBuilder suffix = new StringBuilder();
        if (crossMemory != null && !crossMemory.isBlank()) {
            suffix.append("\n已生成章节的结构化记忆（不要重复展开，只做前后衔接）：\n")
                    .append(crossMemory).append("\n");
        }
        suffix.append("\n本章：").append(chapter).append("\n材料：\n");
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
            suffix.append("\n必须交付 ").append(effectivePractice)
                    .append(" 道练习题；优先使用未重复 P，不足时依据本章 S 编写非重复自编题。")
                    .append("不得使用 S 冒充题库来源。\n");
        } else {
            suffix.append("\npractices 必须输出 []。\n");
        }
        if (lookupCourse) {
            suffix.append("\n注意：本课程为开卷查阅课，以出处索引和概念定位为主，不要生成练习题。\n");
        }
        return new Prompt(system, prefix.toString(), suffix.toString());
    }

    static String depthGuidance(String depth, String courseType) {
        String base = switch (depth == null ? "standard" : depth) {
            case "brief" -> "深度要求（速览）：覆盖本章全部核心主题与必考公式，每条给出精炼结论、关键适用条件与 1 条核心易错提醒；适合考前快速过一遍骨架。";
            case "deep" -> "深度要求（详解）：在标准深度基础上，进一步展开重要定理/公式的推导思路、不同题型/方法的选用决策对比、边界条件分析及典型例题演算要点。";
            default -> "深度要求（标准）：完整覆盖本章知识主线；每个重点主题展开“核心概念/结论 + 公式与适用条件 + 标准解题流程（分步） + 易错点辨析”，必要时使用 <table> 做对比速查。";
        };
        if ("LOOKUP".equals(courseType)) {
            return base + "\n开卷查阅补充要求：按主题完整建立可快速定位的知识条目，附关键概念/公式/算法步骤与横向对比表，并标清每个主题的原文页码入口，不配练习题。";
        }
        return base;
    }

    private static String typeLabel(String type) {
        return switch (type == null ? "HARD" : type) {
            case "PASS" -> "及格导向课，先讲透高频必考点、公式条件与标准解题步骤，次要推导可简略";
            case "LOOKUP" -> "开卷查阅课，以概念索引和出处为主，不出练习题";
            default -> "硬核核心课，覆盖定义、定理条件、方法步骤与易错点";
        };
    }

    public static String locUnit(String locKind) {
        return switch (locKind == null ? "PAGE" : locKind) {
            case "SLIDE" -> "张";
            case "PARAGRAPH" -> "段";
            default -> "页";
        };
    }
}
