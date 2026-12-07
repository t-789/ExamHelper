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

    private final Db db;

    @Autowired(required = false)
    private PracticeRepository practiceRepository;

    public GuideAssembler(Db db) {
        this.db = db;
    }

    public String assemble(Course course, TaskRow task, List<SectionRow> sections,
                           Map<String, DocumentRow> docs, List<PlanChapter> plan) {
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
            String html = renderCitations(section.html(), citations, docs, cited);
            toc.append("<li><a href=\"#sec-").append(index).append("\">")
                    .append(esc(section.chapter())).append("</a></li>");
            body.append("<section class=\"section\" id=\"sec-").append(index).append("\">");
            body.append(html);
            List<PracticeRepository.Delivered> chapterPractices = allPractices.stream()
                    .filter(item -> section.chapter().equals(item.chapterKey())).toList();
            body.append(renderPractices(chapterPractices, cited, citedUnits));
            body.append("</section>\n");
            index++;
        }

        String sourceIndex = buildSourceIndex(cited, docs,
                db.chunkKnowledgePointsByCourse(course.id())) + buildPracticeIndex(citedUnits);
        String materialNotes = buildMaterialNotes(docs);
        int fileCount = (int) docs.values().stream()
                .filter(d -> "OK".equals(d.status())).count();

        String page = PAGE
                .replace("{{TITLE}}", esc(course.name() + " · 期末复习指南"))
                .replace("{{COURSE}}", esc(course.name()))
                .replace("{{REQUEST}}", esc(task.request() == null ? "" : task.request()))
                .replace("{{META}}", "覆盖 " + sections.size() + " 章 · " + fileCount
                        + " 份资料 · " + cited.size() + " 处原文出处")
                .replace("{{TOC}}", toc.toString())
                .replace("{{BODY}}", body.toString())
                .replace("{{SOURCES}}", sourceIndex)
                .replace("{{MATERIAL_NOTES}}", materialNotes);
        if (page.contains("\\(") || page.contains("\\[") || page.contains("$")) {
            String mathJax = mathJaxSource();
            if (!mathJax.isBlank()) {
                page = page.replace("</body>", MATHJAX_CONFIG + "<script>"
                        + mathJax.replace("</script>", "<\\/script>") + "</script></body>");
            }
        }
        return page;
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
                                   Map<String, DocumentRow> docs, Map<String, ChunkRow> cited) {
        Matcher m = CITATION.matcher(html == null ? "" : html);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String slot = "S" + m.group(1);
            String chunkId = citations.chunkId(slot);
            ChunkRow chunk = chunkId == null ? null : db.getChunk(chunkId);
            if (chunk == null) {
                m.appendReplacement(sb, Matcher.quoteReplacement(
                        "<span class=\"missing-src\">来源缺失</span>"));
                continue;
            }
            DocumentRow doc = docs.get(chunk.documentId());
            cited.putIfAbsent(chunk.id(), chunk);
            String label = "《" + shortName(doc) + "》第 " + loc(chunk) + " " + unit(chunk);
            String anchor = "<a class=\"src\" href=\"#src-" + chunk.id() + "\">" + esc(label) + "</a>";
            m.appendReplacement(sb, Matcher.quoteReplacement(anchor));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private String buildSourceIndex(Map<String, ChunkRow> cited, Map<String, DocumentRow> docs,
                                    Map<String, List<String>> kpByChunk) {
        if (cited.isEmpty()) {
            return "<p class=\"muted\">本章程未产生可索引的出处。</p>";
        }
        List<ChunkRow> sorted = new ArrayList<>(cited.values());
        sorted.sort(Comparator.comparing((ChunkRow c) -> {
            DocumentRow d = docs.get(c.documentId());
            return d == null ? "" : d.relPath();
        }).thenComparingInt(ChunkRow::locStart));
        StringBuilder sb = new StringBuilder();
        sb.append("<table class=\"source-table\"><thead><tr>")
                .append("<th>出处</th><th>位置</th><th>内容摘要与原文</th></tr></thead><tbody>");
        for (ChunkRow c : sorted) {
            DocumentRow d = docs.get(c.documentId());
            String summary = trim(c.summary(), 180);
            List<String> kps = kpByChunk == null
                    ? List.of() : kpByChunk.getOrDefault(c.id(), List.of());
            com.examhelper.ingest.CitationTextCleaner.Cleaned cleaned =
                    com.examhelper.ingest.CitationTextCleaner.formatForDisplay(c.text());
            sb.append("<tr id=\"src-").append(c.id()).append("\"><td>")
                    .append(esc(d == null ? "未知文件" : d.relPath())).append("</td><td>")
                    .append(loc(c)).append(" ").append(unit(c)).append("</td><td>")
                    .append("<div class=\"source-summary\">")
                    .append(esc(summary.isBlank() ? "（暂无摘要）" : summary))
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
            sb.append("<details><summary>展开原始抽取文本（供核对）</summary>");
            if (cleaned.hasFormulaGap()) {
                sb.append("<p class=\"note\">提示：本页包含公式或图示，自动抽取文本可能不完整，请对照原课件核对。</p>");
            }
            sb.append("<pre>").append(esc(cleaned.text()))
                    .append("</pre></details></td></tr>");
        }
        sb.append("</tbody></table>");
        return sb.toString();
    }

    private String renderPractices(List<PracticeRepository.Delivered> practices,
                                   Map<String, ChunkRow> cited,
                                   Map<String, com.examhelper.model.Models.QuestionUnit> citedUnits) {
        if (practices == null || practices.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("<div class=\"practice-block\"><h3>练习题</h3>");
        int index = 1;
        for (PracticeRepository.Delivered item : practices) {
            com.examhelper.model.Models.WriterPractice practice = item.practice();
            String category = practice.sourceKind()
                    == com.examhelper.model.DomainEnums.PracticeSourceKind.SELF ? "自编"
                    : (practice.bankCategory() == com.examhelper.model.DomainEnums.BankCategory.EXAM
                    ? "真题" : "练习");
            String processing = practice.processing() == null ? ""
                    : (practice.processing()
                    == com.examhelper.model.DomainEnums.PracticeProcessing.ORIGINAL
                    ? "·原题" : "·改编");
            sb.append("<article class=\"practice\" id=\"practice-").append(esc(item.practiceId()))
                    .append("\"><p class=\"practice-tag\">").append(category).append(processing);
            if (practice.answerOrigin()
                    == com.examhelper.model.DomainEnums.AnswerOrigin.MODEL_DERIVED) {
                sb.append("·答案为模型推导");
            }
            if (item.reused()) {
                sb.append("·跨章复用，首见「").append(esc(item.firstChapter())).append("」");
            }
            sb.append("</p><h4>").append(index++).append(". ").append(esc(practice.stem()))
                    .append("</h4><details class=\"practice-solution\" open><summary>查看答案与解析</summary>")
                    .append("<p><strong>答案：</strong>").append(esc(practice.answer()))
                    .append("</p><p><strong>解析：</strong>").append(esc(practice.analysis()))
                    .append("</p></details><p class=\"practice-src\">");
            boolean first = true;
            for (String slot : practice.pSlots()) {
                String unitId = practiceRepository.targetId(item.practiceId(), "P", slot);
                com.examhelper.model.Models.QuestionUnit unit =
                        unitId == null ? null : practiceRepository.getUnit(unitId);
                if (unit == null) {
                    sb.append("<span class=\"missing-src\">来源缺失</span> ");
                    continue;
                }
                citedUnits.putIfAbsent(unit.unitId(), unit);
                if (!first) {
                    sb.append(" ");
                }
                first = false;
                sb.append("<a class=\"src\" href=\"#src-p-").append(esc(unit.unitId())).append("\">")
                        .append(esc(slot)).append(" 题库原文</a>");
            }
            for (String slot : practice.sSlots()) {
                String chunkId = practiceRepository.targetId(item.practiceId(), "S", slot);
                ChunkRow chunk = chunkId == null ? null : db.getChunk(chunkId);
                if (chunk == null) {
                    sb.append("<span class=\"missing-src\">来源缺失</span> ");
                } else {
                    cited.putIfAbsent(chunk.id(), chunk);
                    if (!first) {
                        sb.append(" ");
                    }
                    first = false;
                    sb.append("<a class=\"src\" href=\"#src-").append(esc(chunk.id())).append("\">")
                            .append(esc(slot)).append(" 教学原文</a>");
                }
            }
            if (first) {
                sb.append("<span class=\"missing-src\">来源缺失</span>");
            }
            sb.append("</p></article>");
        }
        return sb.append("</div>").toString();
    }

    private String buildPracticeIndex(
            Map<String, com.examhelper.model.Models.QuestionUnit> units) {
        if (units.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("<h3>题库资料出处</h3>")
                .append("<table class=\"source-table\"><thead><tr><th>出处</th><th>位置</th>")
                .append("<th>完整题目原文</th></tr></thead><tbody>");
        for (com.examhelper.model.Models.QuestionUnit unit : units.values()) {
            DocumentRow document = db.getDocument(unit.documentId());
            sb.append("<tr id=\"src-p-").append(esc(unit.unitId())).append("\"><td>")
                    .append(esc(document == null ? "未知文件" : document.relPath()))
                    .append("</td><td>");
            int count = 0;
            for (com.examhelper.model.Models.QuestionLocation location : unit.locations()) {
                if (count++ > 0) {
                    sb.append("；");
                }
                sb.append(esc(location.locKind())).append(" ").append(location.locStart());
                if (location.locStart() != location.locEnd()) {
                    sb.append("-").append(location.locEnd());
                }
            }
            com.examhelper.ingest.CitationTextCleaner.Cleaned cleaned =
                    com.examhelper.ingest.CitationTextCleaner.formatForDisplay(unit.fullText());
            sb.append("</td><td><details><summary>展开完整题目原文</summary>");
            if (cleaned.hasFormulaGap()) {
                sb.append("<p class=\"note\">提示：本题包含公式或图示，自动抽取文本可能不完整，请对照原试卷核对。</p>");
            }
            sb.append("<pre>").append(esc(cleaned.text()))
                    .append("</pre></details></td></tr>");
        }
        return sb.append("</tbody></table>").toString();
    }

    private String buildMaterialNotes(Map<String, DocumentRow> docs) {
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
            return "<p class=\"muted\">全部资料均成功解析。</p>";
        }
        if (!lowText.isEmpty()) {
            sb.append("<h3>未能完整解析的资料</h3><ul>");
            lowText.stream().limit(30).forEach(d -> sb.append("<li>")
                    .append(esc(d.relPath())).append("：").append(esc(d.skipReason())).append("</li>"));
            sb.append("</ul>");
        }
        if (!skipped.isEmpty()) {
            Map<String, Integer> byReason = new LinkedHashMap<>();
            for (DocumentRow d : skipped) {
                String reason = d.skipReason() == null ? "未说明" : d.skipReason();
                byReason.merge(reason, 1, Integer::sum);
            }
            sb.append("<h3>已跳过的文件（").append(skipped.size()).append(" 个）</h3><ul>");
            byReason.forEach((reason, count) -> sb.append("<li>")
                    .append(esc(reason)).append("：").append(count).append(" 个</li>"));
            sb.append("</ul>");
        }
        return sb.toString();
    }

    private static String shortName(DocumentRow doc) {
        if (doc == null) {
            return "未知文件";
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

    private static String unit(ChunkRow c) {
        return com.examhelper.write.PromptBuilder.locUnit(c.locKind());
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
            <html lang="zh-CN">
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
                <h1>{{COURSE}} · 期末复习指南</h1>
                <p class="meta">{{REQUEST}}</p>
                <p class="scope">{{META}}</p>
                <div class="tools">
                  <input id="q" type="search" placeholder="搜索知识点、关键词…" aria-label="搜索">
                  <div class="filters" role="group" aria-label="优先级筛选">
                    <button data-priority="all" class="active">全部</button>
                    <button data-priority="必会">必会</button>
                    <button data-priority="常考">常考</button>
                    <button data-priority="了解">了解</button>
                    <button data-priority="查表定位">查表定位</button>
                  </div>
                  <div class="filters" role="group" aria-label="复习模式">
                    <button id="unmastered-only" type="button">只看未掌握</button>
                    <button id="self-test-toggle" type="button">自测模式</button>
                    <span id="mastery-info" class="muted"></span>
                  </div>
                </div>
              </div>
            </header>
            <div class="layout">
              <nav class="toc" aria-label="目录">
                <h2>目录</h2>
                <ol>{{TOC}}</ol>
                <div class="sub"><ol>
                  <li><a href="#sources">出处索引</a></li>
                  <li><a href="#notes">资料说明</a></li>
                </ol></div>
              </nav>
              <main>
                {{BODY}}
                <section class="section" id="sources">
                  <h2>出处索引</h2>
                  <p class="chapter-lead">点击正文中的出处标签可弹窗核对原文；展开下方条目亦可查看该页抽取到的原文。</p>
                  <div class="table-wrap">{{SOURCES}}</div>
                </section>
              </main>
            </div>
            <footer class="notes" id="notes">
              <div class="box">
                <h2>资料说明</h2>
                <p>本指南的每个知识点均标注了原文出处；未标注出处的内容请以课件原文为准。</p>
                {{MATERIAL_NOTES}}
              </div>
            </footer>
            <div class="float-actions">
              <button id="backlast" type="button" class="hidden">返回上次位置</button>
              <a id="backtop" href="#top">回到顶部</a>
            </div>
            <div id="src-backdrop" class="src-backdrop" aria-hidden="true"></div>
            <aside id="src-drawer" class="src-drawer" role="dialog" aria-modal="true" aria-labelledby="src-drawer-title" aria-hidden="true">
              <div class="src-drawer-head">
                <h2 id="src-drawer-title">原文出处</h2>
                <button id="src-drawer-close" type="button" class="src-drawer-close">关闭</button>
              </div>
              <div id="src-drawer-body" class="src-drawer-body"></div>
              <div class="src-drawer-foot">
                <button id="src-jump-table" type="button" class="src-jump-btn">定位到底部出处索引 →</button>
              </div>
            </aside>
            <script>
            (function () {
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
                masteryInfo.textContent = '已掌握 ' + count + ' / ' + topics.length;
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
                  btn.textContent = done ? '✓ 已掌握' : '待复习';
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
                hint.textContent = '自测模式：点击卡片显示要点内容';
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
                var fileText = cells[0] ? (cells[0].textContent || '').trim() : '未知文件';
                var locText = cells[1] ? (cells[1].textContent || '').trim() : '位置未知';
                if (srcTitle) {
                  srcTitle.textContent = isPractice ? '题库原文出处' : '原文出处';
                }

                var meta = document.createElement('dl');
                meta.className = 'src-meta';
                var dtFile = document.createElement('dt');
                dtFile.textContent = '文件';
                var ddFile = document.createElement('dd');
                ddFile.textContent = fileText;
                var dtLoc = document.createElement('dt');
                dtLoc.textContent = '位置';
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
                  hSummary.textContent = '本页摘要';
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
                hRaw.textContent = isPractice ? '完整题目原文' : '原文片段';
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
                pre.textContent = preEl ? (preEl.textContent || '') : '该出处没有可展示的原文。';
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