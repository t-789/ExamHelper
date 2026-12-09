package com.examhelper.agent;

import com.examhelper.agent.GenerateService.PlanChapter;
import com.examhelper.model.Models.ChunkRow;
import com.examhelper.retrieve.CitationMap;
import com.examhelper.model.Models.Course;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.SectionRow;
import com.examhelper.model.Models.TaskRow;
import com.examhelper.practice.PracticeRepository;
import com.examhelper.store.Db;
import com.examhelper.util.Json;
import org.springframework.beans.factory.annotation.Autowired;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Assembler：把各章内容拼成一份自包含 HTML 复习指南。
 * 负责把 Writer 输出的 [S1] 引用转成可点击的出处锚点，并生成出处索引与资料说明。
 */
@Component
public class GuideAssembler {

    private static final Pattern CITATION = Pattern.compile("\\[S(\\d+)]");
    private static final Pattern H2 = Pattern.compile("(?is)<h2[^>]*>(.*?)</h2>");
    private static final Pattern HTML_TAG = Pattern.compile("(?is)<[^>]+>");

    private final Db db;

    @Autowired(required = false)
    private PracticeRepository practiceRepository;

    public GuideAssembler(Db db) {
        this.db = db;
    }

    public String assemble(Course course, TaskRow task, List<SectionRow> sections,
                           Map<String, DocumentRow> docs, List<PlanChapter> plan) {
        return assemble(course, task, sections, docs, plan, detectLanguage(task));
    }

    public String assemble(Course course, TaskRow task, List<SectionRow> sections,
                           Map<String, DocumentRow> docs, List<PlanChapter> plan,
                           String language) {
        boolean english = "en".equalsIgnoreCase(language);
        boolean humanities = course != null && "HUMANITIES".equalsIgnoreCase(course.type());
        Map<String, PlanChapter> planByChapter = new LinkedHashMap<>();
        for (PlanChapter pc : plan) {
            planByChapter.put(pc.chapter(), pc);
        }
        Map<String, ChunkRow> cited = new LinkedHashMap<>();
        Map<String, com.examhelper.model.Models.QuestionUnit> citedUnits = new LinkedHashMap<>();
        List<PracticeRepository.Delivered> allPractices = practiceRepository == null
                ? List.of() : practiceRepository.listPractices(task.id());
        StringBuilder body = new StringBuilder();
        StringBuilder toc = new StringBuilder();

        int index = 0;
        for (SectionRow section : sections) {
            PlanChapter pc = planByChapter.get(section.chapter());
            CitationMap citations = pc == null
                    ? CitationMap.ofMap(Map.of()) : CitationMap.ofMap(pc.citations());
            String html = renderCitations(section.html(), citations, docs, cited, english);
            String tocLabel = english
                    ? extractHeadingTitle(section.html(), section.chapter())
                    : section.chapter();
            toc.append("<li><a href=\"#sec-").append(index).append("\">")
                    .append(esc(tocLabel)).append("</a></li>");
            body.append("<section class=\"section\" id=\"sec-").append(index).append("\">");
            body.append(html);
            List<PracticeRepository.Delivered> chapterPractices = allPractices.stream()
                    .filter(item -> section.chapter().equals(item.chapterKey())).toList();
            body.append(renderPractices(chapterPractices, cited, citedUnits, english, humanities));
            body.append("</section>\n");
            index++;
        }

        String sourceIndex = buildSourceIndex(cited, docs,
                db.chunkKnowledgePointsByCourse(course.id()), english)
                + buildPracticeIndex(citedUnits, english);
        String materialNotes = buildMaterialNotes(docs, english);
        int fileCount = (int) docs.values().stream()
                .filter(d -> "OK".equals(d.status())).count();
        int lowTextCount = (int) docs.values().stream()
                .filter(d -> "LOW_TEXT".equals(d.status()) || "ERROR".equals(d.status())).count();
        int skippedCount = (int) docs.values().stream()
                .filter(d -> "SKIPPED".equals(d.status())).count();
        String transparencyCard = buildTransparencySummary(
                sections.size(), fileCount, cited.size(), lowTextCount, skippedCount,
                allPractices, english, humanities);

        String titleSuffix = english ? "Study Guide" : "期末复习指南";
        String meta = english
                ? sections.size() + " chapter(s) · " + fileCount + " source file(s) · "
                + cited.size() + " grounded citation(s)"
                : "覆盖 " + sections.size() + " 章 · " + fileCount
                + " 份资料 · " + cited.size() + " 处原文出处";

        String page = PAGE
                .replace("{{LANG}}", english ? "en" : "zh-CN")
                .replace("{{TITLE}}", esc(course.name() + " · " + titleSuffix))
                .replace("{{HEADING}}", esc(course.name() + " · " + titleSuffix))
                .replace("{{REQUEST}}", esc(task.request() == null ? "" : task.request()))
                .replace("{{META}}", meta)
                .replace("{{SEARCH_PLACEHOLDER}}", english
                        ? "Search concepts, arguments, keywords…" : "搜索知识点、关键词…")
                .replace("{{SEARCH_ARIA}}", english ? "Search" : "搜索")
                .replace("{{FILTER_ARIA}}", english ? "Filter by priority" : "优先级筛选")
                .replace("{{FILTER_ALL}}", english ? "All" : "全部")
                .replace("{{FILTER_MUST}}", english ? "Core" : "必会")
                .replace("{{FILTER_OFTEN}}", english ? "High-Freq" : "常考")
                .replace("{{FILTER_KNOW}}", english ? "Context" : "了解")
                .replace("{{FILTER_LOOKUP}}", english ? "Ref" : "查表定位")
                .replace("{{MODE_ARIA}}", english ? "Study modes" : "复习模式")
                .replace("{{UNMASTERED_BTN}}", english ? "Unmastered Only" : "只看未掌握")
                .replace("{{SELF_TEST_BTN}}", english ? "Active Recall Mode" : "自测模式")
                .replace("{{TOC_TITLE}}", english ? "Contents" : "目录")
                .replace("{{TOC}}", toc.toString())
                .replace("{{TOC_SOURCES}}", english ? "Source Index" : "出处索引")
                .replace("{{TOC_NOTES}}", english ? "Material Notes" : "资料说明")
                .replace("{{TRANSPARENCY}}", transparencyCard)
                .replace("{{BODY}}", body.toString())
                .replace("{{SOURCES_TITLE}}", english ? "Source Index" : "出处索引")
                .replace("{{SOURCES_LEAD}}", english
                        ? "Click any citation tag in the text to inspect the original passage in a drawer, or expand entries below."
                        : "点击正文中的出处标签可弹窗核对原文；展开下方条目亦可查看该页抽取到的原文。")
                .replace("{{SOURCES}}", sourceIndex)
                .replace("{{NOTES_TITLE}}", english ? "Material & Integrity Notes" : "资料说明")
                .replace("{{NOTES_LEAD}}", english
                        ? "Every key claim in this guide is bound to a source slot. Please verify unreferenced details against your instructor's original slides or readings."
                        : "本指南的每个知识点均标注了原文出处；未标注出处的内容请以课件原文为准。")
                .replace("{{MATERIAL_NOTES}}", materialNotes)
                .replace("{{BACK_LAST}}", english ? "Back to Position" : "返回上次位置")
                .replace("{{BACK_TOP}}", english ? "Back to Top" : "回到顶部")
                .replace("{{DRAWER_TITLE}}", english ? "Source Passage" : "原文出处")
                .replace("{{DRAWER_CLOSE}}", english ? "Close" : "关闭")
                .replace("{{DRAWER_JUMP}}", english ? "Jump to Source Index →" : "定位到底部出处索引 →")
                .replace("{{JS_I18N}}", jsI18nJson(english));
        if (page.contains("\\(") || page.contains("\\[") || page.contains("$")) {
            String mathJax = mathJaxSource();
            if (!mathJax.isBlank()) {
                page = page.replace("</body>", MATHJAX_CONFIG + "<script>"
                        + mathJax.replace("</script>", "<\\/script>") + "</script></body>");
            }
        }
        return page;
    }

    static String extractHeadingTitle(String html, String fallback) {
        if (html != null && !html.isBlank()) {
            Matcher m = H2.matcher(html);
            if (m.find()) {
                String plain = HTML_TAG.matcher(m.group(1)).replaceAll("")
                        .replace("&amp;", "&")
                        .replace("&lt;", "<")
                        .replace("&gt;", ">")
                        .replace("&quot;", "\"")
                        .replace("&#39;", "'")
                        .replaceAll("\\s+", " ")
                        .strip();
                if (!plain.isEmpty()) {
                    return plain;
                }
            }
        }
        return fallback == null ? "" : fallback;
    }

    static String detectLanguage(TaskRow task) {
        if (task == null || task.scopeJson() == null || task.scopeJson().isBlank()) {
            return "zh";
        }
        try {
            var root = Json.MAPPER.readTree(task.scopeJson());
            String lang = root.path("language").asText("zh");
            return "en".equalsIgnoreCase(lang) ? "en" : "zh";
        } catch (Exception ignored) {
            return "zh";
        }
    }

    private static String jsI18nJson(boolean english) {
        if (english) {
            return "{\"masteredPrefix\":\"Mastered \",\"done\":\"✓ Mastered\",\"todo\":\"To Review\","
                    + "\"selfTestHint\":\"Active Recall: click card to reveal key points\","
                    + "\"unknownFile\":\"Unknown File\",\"unknownLoc\":\"Unknown location\","
                    + "\"practiceTitle\":\"Question Bank Source\",\"sourceTitle\":\"Source Passage\","
                    + "\"file\":\"File\",\"location\":\"Location\",\"summary\":\"Page Summary\","
                    + "\"practiceRaw\":\"Full Question Excerpt\",\"sourceRaw\":\"Extracted Passage\","
                    + "\"noRaw\":\"No extractable source text available.\"}";
        }
        return "{\"masteredPrefix\":\"已掌握 \",\"done\":\"✓ 已掌握\",\"todo\":\"待复习\","
                + "\"selfTestHint\":\"自测模式：点击卡片显示要点内容\","
                + "\"unknownFile\":\"未知文件\",\"unknownLoc\":\"位置未知\","
                + "\"practiceTitle\":\"题库原文出处\",\"sourceTitle\":\"原文出处\","
                + "\"file\":\"文件\",\"location\":\"位置\",\"summary\":\"本页摘要\","
                + "\"practiceRaw\":\"完整题目原文\",\"sourceRaw\":\"原文片段\","
                + "\"noRaw\":\"该出处没有可展示的原文。\"}";
    }

    private String buildTransparencySummary(int chapters, int okFiles, int citations,
                                            int lowTextFiles, int skippedFiles,
                                            List<PracticeRepository.Delivered> practices,
                                            boolean english, boolean humanities) {
        long modelDerivedCount = practices == null ? 0 : practices.stream()
                .filter(p -> p.practice() != null
                        && p.practice().answerOrigin()
                        == com.examhelper.model.DomainEnums.AnswerOrigin.MODEL_DERIVED)
                .count();
        StringBuilder sb = new StringBuilder("<section class=\"transparency-card\" id=\"transparency\">");
        if (english) {
            sb.append("<h2>AI Transparency &amp; Academic Integrity Summary</h2>")
                    .append("<div class=\"transparency-grid\">")
                    .append("<div class=\"t-stat\"><strong>").append(citations)
                    .append("</strong><span>Grounded Source Citations</span></div>")
                    .append("<div class=\"t-stat\"><strong>").append(okFiles)
                    .append("</strong><span>Parsed Course Files</span></div>")
                    .append("<div class=\"t-stat\"><strong>").append(lowTextFiles + skippedFiles)
                    .append("</strong><span>Low-Text / Skipped Files</span></div>")
                    .append("</div><ul>")
                    .append("<li><strong>Verifiability:</strong> Claims are linked to exact course slides/pages via clickable source tags. Verify critical details against the original reading.</li>")
                    .append("<li><strong>Academic Integrity:</strong> Designed for active recall and self-study—not for ghostwriting essays or assignments.");
            if (modelDerivedCount > 0) {
                sb.append(" Includes ").append(modelDerivedCount)
                        .append(humanities
                                ? " model-generated discussion point(s) (not instructor-verified)."
                                : " model-derived solution(s) (not instructor-verified).");
            }
            sb.append("</li>")
                    .append("<li><strong>Coverage &amp; Privacy:</strong> Materials are stored locally for personal study only.");
            if (lowTextFiles > 0 || skippedFiles > 0) {
                sb.append(" <strong>Notice:</strong> ").append(lowTextFiles)
                        .append(" low-text/error file(s) and ").append(skippedFiles)
                        .append(" skipped file(s) could not be fully parsed—see <a href=\"#notes\">Material Notes</a>.");
            } else {
                sb.append(" All uploaded files were parsed cleanly.");
            }
            sb.append("</li></ul></section>");
        } else {
            sb.append("<h2>AI 透明性与学术诚信说明</h2>")
                    .append("<div class=\"transparency-grid\">")
                    .append("<div class=\"t-stat\"><strong>").append(citations)
                    .append("</strong><span>可核验原文出处</span></div>")
                    .append("<div class=\"t-stat\"><strong>").append(okFiles)
                    .append("</strong><span>已解析课程资料</span></div>")
                    .append("<div class=\"t-stat\"><strong>").append(lowTextFiles + skippedFiles)
                    .append("</strong><span>低文本 / 已跳过文件</span></div>")
                    .append("</div><ul>")
                    .append("<li><strong>可核验溯源：</strong>核心结论均绑定至课件原页码/张号，点击标签可弹出原文抽屉核对。</li>")
                    .append("<li><strong>学术诚信边界：</strong>本工具用于辅助主动复习与自测，不替代阅读与独立思考。");
            if (modelDerivedCount > 0) {
                sb.append("其中含 ").append(modelDerivedCount).append(" 条模型推导解析（未经教师核验）。");
            }
            sb.append("</li>")
                    .append("<li><strong>解析盲区与隐私：</strong>资料仅在本地私有存储，不进入公共模型训练。");
            if (lowTextFiles > 0 || skippedFiles > 0) {
                sb.append("当前有 ").append(lowTextFiles).append(" 份低文本/失败文件、")
                        .append(skippedFiles).append(" 份已跳过文件，详情见底部<a href=\"#notes\">资料说明</a>。");
            } else {
                sb.append("本次全部课程资料均已完整解析。");
            }
            sb.append("</li></ul></section>");
        }
        return sb.toString();
    }

    private static final String MATHJAX_CONFIG = """
            <script>window.MathJax={tex:{inlineMath:[['\\\\(','\\\\)'],['$','$']],displayMath:[['\\\\[','\\\\]'],['$$','$$']]},svg:{fontCache:'local'},options:{enableMenu:false},startup:{typeset:true}};</script>
            """;

    private static volatile String mathJaxSource;

    private static String mathJaxSource() {
        String cached = mathJaxSource;
        if (cached != null) {
            return cached;
        }
        synchronized (GuideAssembler.class) {
            if (mathJaxSource == null) {
                try (var in = GuideAssembler.class.getResourceAsStream(
                        "/static/vendor/mathjax/tex-svg.js")) {
                    mathJaxSource = in == null ? "" : new String(in.readAllBytes(),
                            java.nio.charset.StandardCharsets.UTF_8);
                } catch (Exception e) {
                    mathJaxSource = "";
                }
            }
            return mathJaxSource;
        }
    }

    /** 槽位由 CitationMap 显式解析，重排/丢块/重试都不会错位；未映射显示"来源缺失"。 */
    private String renderCitations(String html, CitationMap citations,
                                   Map<String, DocumentRow> docs, Map<String, ChunkRow> cited,
                                   boolean english) {
        Matcher m = CITATION.matcher(html == null ? "" : html);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String slot = "S" + m.group(1);
            String chunkId = citations.chunkId(slot);
            ChunkRow chunk = chunkId == null ? null : db.getChunk(chunkId);
            if (chunk == null) {
                m.appendReplacement(sb, Matcher.quoteReplacement(
                        "<span class=\"missing-src\">"
                                + (english ? "Source Missing" : "来源缺失") + "</span>"));
                continue;
            }
            DocumentRow doc = docs.get(chunk.documentId());
            cited.putIfAbsent(chunk.id(), chunk);
            String label = english
                    ? shortName(doc, true) + " · " + unit(chunk, true) + " " + loc(chunk)
                    : "《" + shortName(doc, false) + "》第 " + loc(chunk) + " " + unit(chunk, false);
            String anchor = "<a class=\"src\" href=\"#src-" + chunk.id() + "\">" + esc(label) + "</a>";
            m.appendReplacement(sb, Matcher.quoteReplacement(anchor));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private String buildSourceIndex(Map<String, ChunkRow> cited, Map<String, DocumentRow> docs,
                                    Map<String, List<String>> kpByChunk, boolean english) {
        if (cited.isEmpty()) {
            return "<p class=\"muted\">"
                    + (english ? "No indexable source citations in this guide." : "本章程未产生可索引的出处。")
                    + "</p>";
        }
        List<ChunkRow> sorted = new ArrayList<>(cited.values());
        sorted.sort(Comparator.comparing((ChunkRow c) -> {
            DocumentRow d = docs.get(c.documentId());
            return d == null ? "" : d.relPath();
        }).thenComparingInt(ChunkRow::locStart));
        StringBuilder sb = new StringBuilder();
        sb.append("<table class=\"source-table\"><thead><tr>")
                .append(english
                        ? "<th>Source File</th><th>Location</th><th>Summary &amp; Extracted Passage</th>"
                        : "<th>出处</th><th>位置</th><th>内容摘要与原文</th>")
                .append("</tr></thead><tbody>");
        for (ChunkRow c : sorted) {
            DocumentRow d = docs.get(c.documentId());
            String summary = trim(c.summary(), 180);
            List<String> kps = kpByChunk == null
                    ? List.of() : kpByChunk.getOrDefault(c.id(), List.of());
            com.examhelper.ingest.CitationTextCleaner.Cleaned cleaned =
                    com.examhelper.ingest.CitationTextCleaner.formatForDisplay(c.text());
            sb.append("<tr id=\"src-").append(c.id()).append("\"><td>")
                    .append(esc(d == null ? (english ? "Unknown File" : "未知文件") : d.relPath()))
                    .append("</td><td>")
                    .append(english ? unit(c, true) + " " + loc(c) : loc(c) + " " + unit(c, false))
                    .append("</td><td>")
                    .append("<div class=\"source-summary\">")
                    .append(esc(summary.isBlank()
                            ? (english ? "(No summary)" : "（暂无摘要）") : summary))
                    .append("</div>");
            if (!kps.isEmpty()) {
                sb.append("<div class=\"kp-tags\">");
                int count = 0;
                for (String kp : kps) {
                    if (kp == null || kp.isBlank()) {
                        continue;
                    }
                    sb.append("<span class=\"kp-tag\">").append(esc(kp)).append("</span>");
                    if (++count >= 5) {
                        break;
                    }
                }
                sb.append("</div>");
            }
            sb.append("<details><summary>")
                    .append(english ? "Expand extracted passage (for verification)" : "展开原始抽取文本（供核对）")
                    .append("</summary>");
            if (cleaned.hasFormulaGap()) {
                sb.append("<p class=\"note\">")
                        .append(english
                                ? "Note: This page contains equations or diagrams; extracted text may be incomplete—verify against the original slide."
                                : "提示：本页包含公式或图示，自动抽取文本可能不完整，请对照原课件核对。")
                        .append("</p>");
            }
            sb.append("<pre>").append(esc(cleaned.text()))
                    .append("</pre></details></td></tr>");
        }
        sb.append("</tbody></table>");
        return sb.toString();
    }

    private String renderPractices(List<PracticeRepository.Delivered> practices,
                                   Map<String, ChunkRow> cited,
                                   Map<String, com.examhelper.model.Models.QuestionUnit> citedUnits,
                                   boolean english, boolean humanities) {
        if (practices == null || practices.isEmpty()) {
            return "";
        }
        String heading = english
                ? (humanities ? "Case Analysis &amp; Discussion Prompts" : "Practice Questions")
                : (humanities ? "案例分析与讨论题" : "练习题");
        StringBuilder sb = new StringBuilder("<div class=\"practice-block\"><h3>")
                .append(heading).append("</h3>");
        int index = 1;
        for (PracticeRepository.Delivered item : practices) {
            com.examhelper.model.Models.WriterPractice practice = item.practice();
            String category;
            if (english) {
                category = practice.sourceKind()
                        == com.examhelper.model.DomainEnums.PracticeSourceKind.SELF
                        ? (humanities ? "Grounded Case Prompt" : "Self-Authored")
                        : (practice.bankCategory() == com.examhelper.model.DomainEnums.BankCategory.EXAM
                        ? "Past Exam" : "Homework");
            } else {
                category = practice.sourceKind()
                        == com.examhelper.model.DomainEnums.PracticeSourceKind.SELF ? "自编"
                        : (practice.bankCategory() == com.examhelper.model.DomainEnums.BankCategory.EXAM
                        ? "真题" : "练习");
            }
            String processing = "";
            if (practice.processing() != null) {
                boolean orig = practice.processing()
                        == com.examhelper.model.DomainEnums.PracticeProcessing.ORIGINAL;
                processing = english ? (orig ? " · Original" : " · Adapted")
                        : (orig ? "·原题" : "·改编");
            }
            sb.append("<article class=\"practice\" id=\"practice-").append(esc(item.practiceId()))
                    .append("\"><p class=\"practice-tag\">").append(category).append(processing);
            if (practice.answerOrigin()
                    == com.examhelper.model.DomainEnums.AnswerOrigin.MODEL_DERIVED) {
                sb.append(english
                        ? " · Model-Derived (Not Instructor-Verified)"
                        : "·答案为模型推导（未经教师核验）");
            }
            if (item.reused()) {
                sb.append(english
                        ? " · Cross-chapter reuse (first seen in \"" + esc(item.firstChapter()) + "\")"
                        : "·跨章复用，首见「" + esc(item.firstChapter()) + "」");
            }
            String summaryText = english
                    ? (humanities ? "View Key Discussion Points &amp; Reasoning" : "View Answer &amp; Analysis")
                    : (humanities ? "查看核心论点与论证思路" : "查看答案与解析");
            String answerLabel = english
                    ? (humanities ? "Key Discussion Points:" : "Answer:")
                    : (humanities ? "核心论点：" : "答案：");
            String analysisLabel = english
                    ? (humanities ? "Suggested Reasoning:" : "Analysis:")
                    : (humanities ? "论证思路：" : "解析：");
            sb.append("</p><h4>").append(index++).append(". ").append(esc(practice.stem()))
                    .append("</h4><details class=\"practice-solution\" open><summary>")
                    .append(summaryText).append("</summary>")
                    .append("<p><strong>").append(answerLabel).append("</strong> ")
                    .append(esc(practice.answer()))
                    .append("</p><p><strong>").append(analysisLabel).append("</strong> ")
                    .append(esc(practice.analysis()))
                    .append("</p></details><p class=\"practice-src\">");
            boolean first = true;
            for (String slot : practice.pSlots()) {
                String unitId = practiceRepository.targetId(item.practiceId(), "P", slot);
                com.examhelper.model.Models.QuestionUnit unit =
                        unitId == null ? null : practiceRepository.getUnit(unitId);
                if (unit == null) {
                    sb.append("<span class=\"missing-src\">")
                            .append(english ? "Source Missing" : "来源缺失").append("</span> ");
                    continue;
                }
                citedUnits.putIfAbsent(unit.unitId(), unit);
                if (!first) {
                    sb.append(" ");
                }
                first = false;
                sb.append("<a class=\"src\" href=\"#src-p-").append(esc(unit.unitId())).append("\">")
                        .append(esc(slot)).append(english ? " Bank Source" : " 题库原文").append("</a>");
            }
            for (String slot : practice.sSlots()) {
                String chunkId = practiceRepository.targetId(item.practiceId(), "S", slot);
                ChunkRow chunk = chunkId == null ? null : db.getChunk(chunkId);
                if (chunk == null) {
                    sb.append("<span class=\"missing-src\">")
                            .append(english ? "Source Missing" : "来源缺失").append("</span> ");
                } else {
                    cited.putIfAbsent(chunk.id(), chunk);
                    if (!first) {
                        sb.append(" ");
                    }
                    first = false;
                    sb.append("<a class=\"src\" href=\"#src-").append(esc(chunk.id())).append("\">")
                            .append(esc(slot)).append(english ? " Course Source" : " 教学原文").append("</a>");
                }
            }
            if (first) {
                sb.append("<span class=\"missing-src\">")
                        .append(english ? "Source Missing" : "来源缺失").append("</span>");
            }
            sb.append("</p></article>");
        }
        return sb.append("</div>").toString();
    }

    private String buildPracticeIndex(
            Map<String, com.examhelper.model.Models.QuestionUnit> units, boolean english) {
        if (units.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(english ? "<h3>Question Bank Sources</h3>" : "<h3>题库资料出处</h3>")
                .append("<table class=\"source-table\"><thead><tr>")
                .append(english
                        ? "<th>Source File</th><th>Location</th><th>Full Question Excerpt</th>"
                        : "<th>出处</th><th>位置</th><th>完整题目原文</th>")
                .append("</tr></thead><tbody>");
        for (com.examhelper.model.Models.QuestionUnit unit : units.values()) {
            DocumentRow document = db.getDocument(unit.documentId());
            sb.append("<tr id=\"src-p-").append(esc(unit.unitId())).append("\"><td>")
                    .append(esc(document == null ? (english ? "Unknown File" : "未知文件") : document.relPath()))
                    .append("</td><td>");
            int count = 0;
            for (com.examhelper.model.Models.QuestionLocation location : unit.locations()) {
                if (count++ > 0) {
                    sb.append(english ? "; " : "；");
                }
                sb.append(esc(location.locKind())).append(" ").append(location.locStart());
                if (location.locStart() != location.locEnd()) {
                    sb.append("-").append(location.locEnd());
                }
            }
            com.examhelper.ingest.CitationTextCleaner.Cleaned cleaned =
                    com.examhelper.ingest.CitationTextCleaner.formatForDisplay(unit.fullText());
            sb.append("</td><td><details><summary>")
                    .append(english ? "Expand full question excerpt" : "展开完整题目原文")
                    .append("</summary>");
            if (cleaned.hasFormulaGap()) {
                sb.append("<p class=\"note\">")
                        .append(english
                                ? "Note: This question contains equations or diagrams; verify against the original paper."
                                : "提示：本题包含公式或图示，自动抽取文本可能不完整，请对照原试卷核对。")
                        .append("</p>");
            }
            sb.append("<pre>").append(esc(cleaned.text()))
                    .append("</pre></details></td></tr>");
        }
        return sb.append("</tbody></table>").toString();
    }

    private String buildMaterialNotes(Map<String, DocumentRow> docs, boolean english) {
        List<DocumentRow> skipped = new ArrayList<>();
        List<DocumentRow> lowText = new ArrayList<>();
        for (DocumentRow d : docs.values()) {
            if ("SKIPPED".equals(d.status())) {
                skipped.add(d);
            } else if ("LOW_TEXT".equals(d.status()) || "ERROR".equals(d.status())) {
                lowText.add(d);
            }
        }
        StringBuilder sb = new StringBuilder();
        if (skipped.isEmpty() && lowText.isEmpty()) {
            return "<p class=\"muted\">"
                    + (english ? "All uploaded course materials were parsed successfully." : "全部资料均成功解析。")
                    + "</p>";
        }
        if (!lowText.isEmpty()) {
            sb.append(english ? "<h3>Partially Parsed / Low-Text Materials</h3><ul>" : "<h3>未能完整解析的资料</h3><ul>");
            lowText.stream().limit(30).forEach(d -> sb.append("<li>")
                    .append(esc(d.relPath())).append(english ? ": " : "：")
                    .append(esc(d.skipReason())).append("</li>"));
            sb.append("</ul>");
        }
        if (!skipped.isEmpty()) {
            Map<String, Integer> byReason = new LinkedHashMap<>();
            for (DocumentRow d : skipped) {
                String reason = d.skipReason() == null ? (english ? "Unspecified" : "未说明") : d.skipReason();
                byReason.merge(reason, 1, Integer::sum);
            }
            sb.append(english
                    ? "<h3>Skipped Files (" + skipped.size() + ")</h3><ul>"
                    : "<h3>已跳过的文件（" + skipped.size() + " 个）</h3><ul>");
            byReason.forEach((reason, count) -> sb.append("<li>")
                    .append(esc(reason)).append(english ? ": " + count + " file(s)" : "：" + count + " 个")
                    .append("</li>"));
            sb.append("</ul>");
        }
        return sb.toString();
    }

    private static String shortName(DocumentRow doc, boolean english) {
        if (doc == null) {
            return english ? "Unknown File" : "未知文件";
        }
        String path = doc.relPath();
        int i = path.lastIndexOf('/');
        return i >= 0 ? path.substring(i + 1) : path;
    }

    private static String loc(ChunkRow c) {
        if (c.locStart() == c.locEnd()) {
            return String.valueOf(c.locStart());
        }
        return c.locStart() + "-" + c.locEnd();
    }

    private static String unit(ChunkRow c, boolean english) {
        return english
                ? com.examhelper.write.PromptBuilder.locUnitEn(c.locKind())
                : com.examhelper.write.PromptBuilder.locUnit(c.locKind());
    }

    private static String trim(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    private static final String PAGE = """
            <!doctype html>
            <html lang="{{LANG}}">
            <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <title>{{TITLE}}</title>
            <style>
            :root {
              color-scheme: light;
              --bg: #f6f7f5;
              --paper: #ffffff;
              --text: #1f2933;
              --muted: #5d6673;
              --line: #dfe3e8;
              --accent: #0f766e;
              --warn: #b45309;
            }
            * { box-sizing: border-box; }
            body {
              margin: 0;
              font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", "Noto Sans CJK SC",
                "PingFang SC", "Microsoft YaHei", sans-serif;
              background: var(--bg);
              color: var(--text);
              line-height: 1.7;
            }
            a { color: var(--accent); }
            header.top {
              background: var(--paper);
              border-bottom: 1px solid var(--line);
              padding: 22px 24px 14px;
            }
            header.top .wrap { max-width: 1180px; margin: 0 auto; }
            header.top h1 { margin: 0 0 6px; font-size: 1.6rem; letter-spacing: .01em; }
            header.top .meta { margin: 0 0 4px; color: var(--muted); font-size: .95rem; }
            header.top .scope { margin: 0 0 14px; color: var(--muted); font-size: .88rem; }
            .tools { display: flex; flex-wrap: wrap; gap: 10px; align-items: center; }
            #q {
              flex: 1 1 220px; max-width: 360px; padding: 8px 12px;
              border: 1px solid var(--line); border-radius: 8px; font: inherit; background: #fff;
            }
            .filters { display: flex; gap: 6px; flex-wrap: wrap; }
            .filters button {
              border: 1px solid var(--line); background: #fff; color: var(--text);
              border-radius: 999px; padding: 5px 12px; font: inherit; font-size: .88rem;
              cursor: pointer;
            }
            .filters button.active { background: var(--accent); border-color: var(--accent); color: #fff; }
            .layout { max-width: 1180px; margin: 0 auto; padding: 24px; display: grid;
              grid-template-columns: 236px minmax(0, 1fr); gap: 28px; align-items: start; }
            nav.toc {
              position: sticky; top: 16px; background: var(--paper);
              border: 1px solid var(--line); border-radius: 10px; padding: 14px 16px;
              max-height: calc(100vh - 40px); overflow: auto;
            }
            nav.toc h2 { font-size: .85rem; letter-spacing: .08em; color: var(--muted);
              margin: 0 0 8px; text-transform: uppercase; }
            nav.toc ol { list-style: none; margin: 0; padding: 0; font-size: .92rem; }
            nav.toc li { margin: 4px 0; }
            nav.toc a { text-decoration: none; }
            nav.toc a:hover { text-decoration: underline; }
            nav.toc .sub { margin-top: 14px; border-top: 1px solid var(--line); padding-top: 10px; }
            main { min-width: 0; }
            .section {
              background: var(--paper); border: 1px solid var(--line); border-radius: 12px;
              padding: 22px 26px; margin-bottom: 24px;
            }
            .transparency-card {
              background: #f0fdfa; border: 1px solid #99f6e4; border-radius: 12px;
              padding: 16px 20px; margin-bottom: 20px; font-size: .9rem;
            }
            .transparency-card h2 {
              margin: 0 0 10px; font-size: 1rem; color: #115e59;
            }
            .transparency-grid {
              display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 10px;
              margin-bottom: 10px;
            }
            .t-stat {
              background: #fff; border: 1px solid #ccfbf1; border-radius: 8px;
              padding: 8px 10px; display: flex; flex-direction: column;
            }
            .t-stat strong { font-size: 1.15rem; color: var(--accent); line-height: 1.2; }
            .t-stat span { font-size: .78rem; color: var(--muted); }
            .transparency-card ul { margin: 6px 0 0; padding-left: 18px; color: #134e4a; }
            .transparency-card li { margin: 3px 0; }
            .section h2 { margin: 0 0 4px; font-size: 1.35rem; }
            .chapter-lead { color: var(--muted); font-size: .9rem; margin: 0 0 14px; }
            .topic { border-top: 1px solid var(--line); padding-top: 14px; margin-top: 14px; transition: opacity .15s; }
            .topic:first-of-type { border-top: 0; }
            .topic-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 10px; }
            .topic-head h3 { margin: 0 0 6px; font-size: 1.05rem; flex: 1; }
            .topic h3 { margin: 0 0 6px; font-size: 1.05rem; }
            .topic-check {
              border: 1px solid var(--line); background: #fff; color: var(--muted);
              border-radius: 999px; padding: 3px 10px; font: inherit; font-size: .8rem;
              cursor: pointer; white-space: nowrap; flex-shrink: 0;
            }
            .topic-check:hover { border-color: var(--accent); color: var(--accent); }
            .topic-check.done { background: #ecfdf5; border-color: #6ee7b7; color: #065f46; font-weight: 600; }
            .topic.mastered { opacity: .78; }
            .self-test-hint {
              display: none; margin: 4px 0 6px; font-size: .8rem; color: var(--accent);
            }
            .self-test-mode .topic:not(.revealed) { cursor: pointer; }
            .self-test-mode .topic:not(.revealed) .self-test-hint { display: block; }
            .self-test-mode .topic:not(.revealed) > :not(h3):not(.topic-head):not(.self-test-hint) {
              filter: blur(6px);
              user-select: none;
              transition: filter .15s;
            }
            .self-test-mode .topic.revealed > :not(h3):not(.topic-head):not(.self-test-hint) {
              filter: none;
            }
            .practice { border-top: 1px solid var(--line); padding-top: 12px; margin-top: 12px; }
            .practice-tag { margin: 0 0 4px; font-size: .82rem; color: var(--muted); }
            .practice-solution {
              margin: 8px 0; padding: 8px 12px; background: #f8faf9;
              border: 1px solid var(--line); border-radius: 8px;
            }
            .practice-solution summary { font-size: .88rem; font-weight: 600; color: var(--accent); }
            .practice-solution p { margin: 6px 0 0; }
            .topic ul { margin: 6px 0 8px; padding-left: 20px; }
            .topic li { margin: 3px 0; }
            .note { color: var(--muted); font-size: .92rem; }
            .badge {
              display: inline-block; padding: 2px 9px; border-radius: 999px;
              font-size: .82rem; white-space: nowrap; background: #eef1f4; color: #334155;
            }
            .badge.must { background: #fde8e8; color: #b91c1c; }
            .badge.often { background: #fef3e2; color: #b45309; }
            .badge.know { background: #eef1f4; color: #475569; }
            .badge.lookup { background: #e8f1fd; color: #1d4ed8; }
            a.src {
              display: inline-block; font-size: .82rem; color: var(--muted);
              background: #f1f4f2; border: 1px solid var(--line); border-radius: 6px;
              padding: 0 6px; margin-left: 4px; text-decoration: none;
            }
            a.src:hover { color: var(--accent); border-color: var(--accent); }
            .missing-src {
              display: inline-block; padding: 0 6px; border-radius: 6px;
              background: #fde8e8; color: #b91c1c; font-size: .8rem;
            }
            .source-line { margin: 6px 0 0; }
            .source-table { width: 100%; border-collapse: collapse; font-size: .92rem; }
            .source-table th, .source-table td {
              border: 1px solid var(--line); padding: 8px 10px; vertical-align: top; text-align: left;
            }
            .source-table th { background: #f3f5f7; font-weight: 600; }
            .source-table pre {
              white-space: pre-wrap; word-break: break-word; margin: 6px 0 0;
              font-family: inherit; font-size: .88rem; color: var(--muted);
            }
            .source-summary { margin-bottom: 6px; color: var(--text); }
            .kp-tags { display: flex; flex-wrap: wrap; gap: 4px; margin-bottom: 6px; }
            .kp-tag {
              display: inline-block; font-size: .78rem; padding: 1px 8px;
              border-radius: 999px; background: #eef1f4; color: #334155;
            }
            details summary { cursor: pointer; color: var(--muted); }
            .table-wrap { overflow-x: auto; }
            table { width: 100%; border-collapse: collapse; }
            th, td { border: 1px solid var(--line); padding: 8px 10px; vertical-align: top; }
            .muted { color: var(--muted); }
            footer.notes { max-width: 1180px; margin: 0 auto 40px; padding: 0 24px; }
            footer.notes .box {
              background: var(--paper); border: 1px solid var(--line); border-radius: 12px;
              padding: 18px 22px; color: var(--muted); font-size: .9rem;
            }
            footer.notes h2 { color: var(--text); font-size: 1.1rem; margin: 0 0 8px; }
            footer.notes h3 { color: var(--text); font-size: .95rem; margin: 12px 0 4px; }
            .float-actions {
              position: fixed; right: 18px; bottom: 18px; z-index: 40;
              display: flex; flex-direction: column; align-items: flex-end; gap: 8px;
            }
            #backtop, #backlast {
              background: var(--accent); color: #fff; border: 0; border-radius: 999px;
              padding: 8px 14px; text-decoration: none; font: inherit; font-size: .85rem;
              cursor: pointer; box-shadow: 0 2px 8px rgba(0,0,0,.18);
            }
            #backlast { background: #1e293b; }
            #backlast:hover { background: #0f172a; }
            .src-backdrop {
              position: fixed; inset: 0; z-index: 60;
              background: rgba(15, 23, 42, .38);
              opacity: 0; pointer-events: none; transition: opacity .18s ease;
            }
            .src-backdrop.open { opacity: 1; pointer-events: auto; }
            .src-drawer {
              position: fixed; top: 0; right: 0; bottom: 0; z-index: 70;
              width: min(460px, 92vw); background: var(--paper);
              border-left: 1px solid var(--line);
              box-shadow: -8px 0 28px rgba(15, 23, 42, .16);
              display: flex; flex-direction: column;
              transform: translateX(100%); transition: transform .2s ease;
            }
            .src-drawer.open { transform: translateX(0); }
            .src-drawer-head {
              display: flex; align-items: center; justify-content: space-between; gap: 12px;
              padding: 14px 18px; border-bottom: 1px solid var(--line);
            }
            .src-drawer-head h2 { margin: 0; font-size: 1.05rem; }
            .src-drawer-close {
              border: 1px solid var(--line); background: #fff; color: var(--text);
              border-radius: 8px; padding: 4px 10px; font: inherit; font-size: .85rem;
              cursor: pointer;
            }
            .src-drawer-close:hover { border-color: var(--accent); color: var(--accent); }
            .src-drawer-body {
              flex: 1; overflow-y: auto; padding: 16px 18px; font-size: .92rem;
            }
            .src-drawer-body h3 { margin: 14px 0 6px; font-size: .92rem; color: var(--muted); }
            .src-meta {
              display: grid; grid-template-columns: 56px 1fr; gap: 6px 10px;
              margin: 0 0 10px; padding: 10px 12px; background: #f8faf9;
              border: 1px solid var(--line); border-radius: 8px; font-size: .88rem;
            }
            .src-meta dt { color: var(--muted); }
            .src-meta dd { margin: 0; word-break: break-all; }
            .src-pre {
              white-space: pre-wrap; word-break: break-word; margin: 6px 0 0;
              padding: 10px 12px; background: #f8faf9; border: 1px solid var(--line);
              border-radius: 8px; font-family: inherit; font-size: .86rem; color: var(--text);
            }
            .src-drawer-foot {
              padding: 12px 18px; border-top: 1px solid var(--line);
              display: flex; justify-content: flex-end; gap: 8px; background: var(--paper);
            }
            .src-jump-btn {
              border: 1px solid var(--line); background: #fff; color: var(--accent);
              border-radius: 8px; padding: 6px 12px; font: inherit; font-size: .85rem;
              cursor: pointer;
            }
            .src-jump-btn:hover { border-color: var(--accent); background: #f0fdfa; }
            tr.src-highlight td { background: #ecfdf5 !important; transition: background .3s; }
            .hidden { display: none !important; }
            @media (max-width: 860px) {
              .layout { grid-template-columns: 1fr; padding: 16px; }
              nav.toc { position: static; max-height: none; }
              .section { padding: 18px; }
              header.top { padding: 16px; }
            }
            @media print {
              @page { size: A4; margin: 14mm 12mm; }
              body { background: #fff; color: #000; -webkit-print-color-adjust: exact; print-color-adjust: exact; }
              header.top { border-bottom: 1px solid #cbd5e1; padding: 0 0 10px; margin-bottom: 12px; }
              header.top .tools, nav.toc, .float-actions, #backtop, #backlast, .src-backdrop, .src-drawer, .topic-check, .self-test-hint { display: none !important; }
              .layout { display: block; max-width: none; padding: 0; }
              .section { border: 0; border-radius: 0; padding: 0 0 12px; margin-bottom: 14px; break-inside: auto; }
              .topic, .practice, .source-table tr { break-inside: avoid; page-break-inside: avoid; }
              .topic.mastered { opacity: 1; }
              .self-test-mode .topic:not(.revealed) > :not(h3):not(.topic-head):not(.self-test-hint) {
                filter: none !important;
                user-select: auto;
              }
              a.src { border: 0; background: none; padding: 0; }
              footer.notes { padding: 0; margin: 12px 0 0; }
            }
            </style>
            </head>
            <body>
            <header class="top">
              <div class="wrap">
                <h1>{{HEADING}}</h1>
                <p class="meta">{{REQUEST}}</p>
                <p class="scope">{{META}}</p>
                <div class="tools">
                  <input id="q" type="search" placeholder="{{SEARCH_PLACEHOLDER}}" aria-label="{{SEARCH_ARIA}}">
                  <div class="filters" role="group" aria-label="{{FILTER_ARIA}}">
                    <button data-priority="all" class="active">{{FILTER_ALL}}</button>
                    <button data-priority="必会">{{FILTER_MUST}}</button>
                    <button data-priority="常考">{{FILTER_OFTEN}}</button>
                    <button data-priority="了解">{{FILTER_KNOW}}</button>
                    <button data-priority="查表定位">{{FILTER_LOOKUP}}</button>
                  </div>
                  <div class="filters" role="group" aria-label="{{MODE_ARIA}}">
                    <button id="unmastered-only" type="button">{{UNMASTERED_BTN}}</button>
                    <button id="self-test-toggle" type="button">{{SELF_TEST_BTN}}</button>
                    <span id="mastery-info" class="muted"></span>
                  </div>
                </div>
              </div>
            </header>
            <div class="layout">
              <nav class="toc" aria-label="{{TOC_TITLE}}">
                <h2>{{TOC_TITLE}}</h2>
                <ol>{{TOC}}</ol>
                <div class="sub"><ol>
                  <li><a href="#sources">{{TOC_SOURCES}}</a></li>
                  <li><a href="#notes">{{TOC_NOTES}}</a></li>
                </ol></div>
              </nav>
              <main>
                {{TRANSPARENCY}}
                {{BODY}}
                <section class="section" id="sources">
                  <h2>{{SOURCES_TITLE}}</h2>
                  <p class="chapter-lead">{{SOURCES_LEAD}}</p>
                  <div class="table-wrap">{{SOURCES}}</div>
                </section>
              </main>
            </div>
            <footer class="notes" id="notes">
              <div class="box">
                <h2>{{NOTES_TITLE}}</h2>
                <p>{{NOTES_LEAD}}</p>
                {{MATERIAL_NOTES}}
              </div>
            </footer>
            <div class="float-actions">
              <button id="backlast" type="button" class="hidden">{{BACK_LAST}}</button>
              <a id="backtop" href="#top">{{BACK_TOP}}</a>
            </div>
            <div id="src-backdrop" class="src-backdrop" aria-hidden="true"></div>
            <aside id="src-drawer" class="src-drawer" role="dialog" aria-modal="true" aria-labelledby="src-drawer-title" aria-hidden="true">
              <div class="src-drawer-head">
                <h2 id="src-drawer-title">{{DRAWER_TITLE}}</h2>
                <button id="src-drawer-close" type="button" class="src-drawer-close">{{DRAWER_CLOSE}}</button>
              </div>
              <div id="src-drawer-body" class="src-drawer-body"></div>
              <div class="src-drawer-foot">
                <button id="src-jump-table" type="button" class="src-jump-btn">{{DRAWER_JUMP}}</button>
              </div>
            </aside>
            <script>
            (function () {
              var I18N = {{JS_I18N}};
              var q = document.getElementById('q');
              var mainEl = document.querySelector('main');
              var topics = Array.prototype.slice.call(document.querySelectorAll('main .topic'));
              var sections = Array.prototype.slice.call(document.querySelectorAll('main .section'));
              var unmasteredBtn = document.getElementById('unmastered-only');
              var selfTestBtn = document.getElementById('self-test-toggle');
              var masteryInfo = document.getElementById('mastery-info');
              var storageKey = 'examhelper:standalone-mastery:' + encodeURIComponent(document.title || 'guide');
              var filter = 'all';
              var unmasteredOnly = false;
              var selfTest = false;
              var mastered = {};

              try {
                var saved = JSON.parse(localStorage.getItem(storageKey) || '[]');
                if (Array.isArray(saved)) {
                  saved.forEach(function (i) { mastered[String(i)] = true; });
                }
              } catch (e) {}

              function saveMastered() {
                try {
                  localStorage.setItem(storageKey, JSON.stringify(Object.keys(mastered)));
                } catch (e) {}
              }

              function updateMasteryInfo() {
                if (!masteryInfo) return;
                if (!topics.length) { masteryInfo.textContent = ''; return; }
                var count = 0;
                topics.forEach(function (_t, idx) { if (mastered[String(idx)]) count++; });
                masteryInfo.textContent = I18N.masteredPrefix + count + ' / ' + topics.length;
              }

              topics.forEach(function (topic, idx) {
                var h3 = topic.querySelector('h3');
                var head = document.createElement('div');
                head.className = 'topic-head';
                if (h3) {
                  topic.insertBefore(head, h3);
                  head.appendChild(h3);
                } else {
                  topic.insertBefore(head, topic.firstChild);
                }
                var btn = document.createElement('button');
                btn.type = 'button';
                btn.className = 'topic-check';
                function syncTopic() {
                  var done = !!mastered[String(idx)];
                  btn.classList.toggle('done', done);
                  btn.textContent = done ? I18N.done : I18N.todo;
                  topic.classList.toggle('mastered', done);
                }
                btn.addEventListener('click', function (ev) {
                  ev.stopPropagation();
                  if (mastered[String(idx)]) delete mastered[String(idx)];
                  else mastered[String(idx)] = true;
                  saveMastered();
                  syncTopic();
                  updateMasteryInfo();
                  apply();
                });
                head.appendChild(btn);
                var hint = document.createElement('p');
                hint.className = 'self-test-hint';
                hint.textContent = I18N.selfTestHint;
                head.insertAdjacentElement('afterend', hint);
                topic.addEventListener('click', function (ev) {
                  if (!selfTest) return;
                  if (ev.target && ev.target.closest && ev.target.closest('a,button,summary,details')) return;
                  topic.classList.toggle('revealed');
                });
                syncTopic();
              });
              updateMasteryInfo();

              function apply() {
                var term = (q && q.value || '').trim().toLowerCase();
                topics.forEach(function (t, idx) {
                  var text = (t.textContent || '').toLowerCase();
                  var priority = t.getAttribute('data-priority') || '';
                  var okText = !term || text.indexOf(term) >= 0;
                  var okPriority = filter === 'all' || priority === filter;
                  var okMastery = !unmasteredOnly || !mastered[String(idx)];
                  t.classList.toggle('hidden', !(okText && okPriority && okMastery));
                });
                sections.forEach(function (s) {
                  if (s.id === 'sources') { return; }
                  var hasTopics = s.querySelector('.topic') !== null;
                  s.classList.toggle('hidden', hasTopics && !s.querySelector('.topic:not(.hidden)'));
                });
              }
              if (q) { q.addEventListener('input', apply); }
              document.querySelectorAll('.filters button[data-priority]').forEach(function (btn) {
                btn.addEventListener('click', function () {
                  document.querySelectorAll('.filters button[data-priority]').forEach(function (b) {
                    b.classList.remove('active');
                  });
                  btn.classList.add('active');
                  filter = btn.getAttribute('data-priority');
                  apply();
                });
              });
              if (unmasteredBtn) {
                unmasteredBtn.addEventListener('click', function () {
                  unmasteredOnly = !unmasteredOnly;
                  unmasteredBtn.classList.toggle('active', unmasteredOnly);
                  apply();
                });
              }
              if (selfTestBtn) {
                selfTestBtn.addEventListener('click', function () {
                  selfTest = !selfTest;
                  selfTestBtn.classList.toggle('active', selfTest);
                  if (mainEl) mainEl.classList.toggle('self-test-mode', selfTest);
                  if (!selfTest) {
                    topics.forEach(function (t) { t.classList.remove('revealed'); });
                  }
                  document.querySelectorAll('details.practice-solution').forEach(function (d) {
                    d.open = !selfTest;
                  });
                });
              }

              var backlastBtn = document.getElementById('backlast');
              var srcBackdrop = document.getElementById('src-backdrop');
              var srcDrawer = document.getElementById('src-drawer');
              var srcTitle = document.getElementById('src-drawer-title');
              var srcBody = document.getElementById('src-drawer-body');
              var srcCloseBtn = document.getElementById('src-drawer-close');
              var srcJumpBtn = document.getElementById('src-jump-table');
              var lastScrollY = null;
              var drawerReturnScrollY = null;
              var lastTrigger = null;
              var activeTargetId = '';

              function showBackLast(scrollY) {
                lastScrollY = scrollY;
                if (backlastBtn) backlastBtn.classList.remove('hidden');
              }

              if (backlastBtn) {
                backlastBtn.addEventListener('click', function () {
                  if (lastScrollY !== null) {
                    window.scrollTo({ top: lastScrollY, behavior: 'smooth' });
                    lastScrollY = null;
                  }
                  backlastBtn.classList.add('hidden');
                });
              }

              document.querySelectorAll('nav.toc a[href^="#"]').forEach(function (tocLink) {
                tocLink.addEventListener('click', function () {
                  showBackLast(window.scrollY || window.pageYOffset || 0);
                });
              });

              function closeSrcDrawer(restoreFocus) {
                if (srcBackdrop) {
                  srcBackdrop.classList.remove('open');
                  srcBackdrop.setAttribute('aria-hidden', 'true');
                }
                if (srcDrawer) {
                  srcDrawer.classList.remove('open');
                  srcDrawer.setAttribute('aria-hidden', 'true');
                }
                if (restoreFocus && lastTrigger && typeof lastTrigger.focus === 'function') {
                  lastTrigger.focus();
                }
              }

              function renderDrawerFromRow(row, isPractice) {
                if (!srcBody) return;
                while (srcBody.firstChild) srcBody.removeChild(srcBody.firstChild);
                var cells = row.querySelectorAll('td');
                var fileText = cells[0] ? (cells[0].textContent || '').trim() : I18N.unknownFile;
                var locText = cells[1] ? (cells[1].textContent || '').trim() : I18N.unknownLoc;
                if (srcTitle) {
                  srcTitle.textContent = isPractice ? I18N.practiceTitle : I18N.sourceTitle;
                }

                var meta = document.createElement('dl');
                meta.className = 'src-meta';
                var dtFile = document.createElement('dt');
                dtFile.textContent = I18N.file;
                var ddFile = document.createElement('dd');
                ddFile.textContent = fileText;
                var dtLoc = document.createElement('dt');
                dtLoc.textContent = I18N.location;
                var ddLoc = document.createElement('dd');
                ddLoc.textContent = locText;
                meta.appendChild(dtFile);
                meta.appendChild(ddFile);
                meta.appendChild(dtLoc);
                meta.appendChild(ddLoc);
                srcBody.appendChild(meta);

                var summaryEl = row.querySelector('.source-summary');
                var kpEls = row.querySelectorAll('.kp-tag');
                if (summaryEl || (kpEls && kpEls.length)) {
                  var hSummary = document.createElement('h3');
                  hSummary.textContent = I18N.summary;
                  srcBody.appendChild(hSummary);
                  if (summaryEl) {
                    var pSummary = document.createElement('p');
                    pSummary.textContent = summaryEl.textContent || '';
                    srcBody.appendChild(pSummary);
                  }
                  if (kpEls && kpEls.length) {
                    var tagWrap = document.createElement('div');
                    tagWrap.className = 'kp-tags';
                    kpEls.forEach(function (kp) {
                      var tag = document.createElement('span');
                      tag.className = 'kp-tag';
                      tag.textContent = kp.textContent || '';
                      tagWrap.appendChild(tag);
                    });
                    srcBody.appendChild(tagWrap);
                  }
                }

                var hRaw = document.createElement('h3');
                hRaw.textContent = isPractice ? I18N.practiceRaw : I18N.sourceRaw;
                srcBody.appendChild(hRaw);

                var noteEl = row.querySelector('.note');
                if (noteEl) {
                  var pNote = document.createElement('p');
                  pNote.className = 'note';
                  pNote.textContent = noteEl.textContent || '';
                  srcBody.appendChild(pNote);
                }

                var preEl = row.querySelector('pre');
                var pre = document.createElement('pre');
                pre.className = 'src-pre';
                pre.textContent = preEl ? (preEl.textContent || '') : I18N.noRaw;
                srcBody.appendChild(pre);
              }

              document.querySelectorAll('a.src[href^="#src-"]').forEach(function (link) {
                link.addEventListener('click', function (ev) {
                  var href = link.getAttribute('href') || '';
                  var targetId = href.slice(1);
                  var row = targetId ? document.getElementById(targetId) : null;
                  if (!row || !srcDrawer) {
                    showBackLast(window.scrollY || window.pageYOffset || 0);
                    return;
                  }
                  ev.preventDefault();
                  drawerReturnScrollY = window.scrollY || window.pageYOffset || 0;
                  lastTrigger = link;
                  activeTargetId = targetId;
                  renderDrawerFromRow(row, targetId.indexOf('src-p-') === 0);
                  if (srcBackdrop) {
                    srcBackdrop.classList.add('open');
                    srcBackdrop.setAttribute('aria-hidden', 'false');
                  }
                  srcDrawer.classList.add('open');
                  srcDrawer.setAttribute('aria-hidden', 'false');
                  if (srcCloseBtn) srcCloseBtn.focus();
                });
              });

              if (srcCloseBtn) {
                srcCloseBtn.addEventListener('click', function () { closeSrcDrawer(true); });
              }
              if (srcBackdrop) {
                srcBackdrop.addEventListener('click', function () { closeSrcDrawer(true); });
              }
              document.addEventListener('keydown', function (ev) {
                if (ev.key === 'Escape' && srcDrawer && srcDrawer.classList.contains('open')) {
                  closeSrcDrawer(true);
                }
              });
              if (srcJumpBtn) {
                srcJumpBtn.addEventListener('click', function () {
                  var target = activeTargetId ? document.getElementById(activeTargetId) : null;
                  var returnY = drawerReturnScrollY !== null
                    ? drawerReturnScrollY : (window.scrollY || window.pageYOffset || 0);
                  closeSrcDrawer(false);
                  if (target) {
                    showBackLast(returnY);
                    var details = target.querySelector('details');
                    if (details) details.open = true;
                    document.querySelectorAll('tr.src-highlight').forEach(function (el) {
                      el.classList.remove('src-highlight');
                    });
                    target.classList.add('src-highlight');
                    target.scrollIntoView({ behavior: 'smooth', block: 'center' });
                  }
                });
              }
            })();
            </script>
            </body>
            </html>
            """;
}