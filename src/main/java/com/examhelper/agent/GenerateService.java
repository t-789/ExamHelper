package com.examhelper.agent;

import com.examhelper.agent.KnowledgeMap.Chapter;
import com.examhelper.config.ExamHelperProperties;
import com.examhelper.llm.LlmClient;
import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.Course;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.SectionRow;
import com.examhelper.model.Models.TaskRow;
import com.examhelper.plan.PlanSpec;
import com.examhelper.plan.ScopeParser;
import com.examhelper.retrieve.CitationMap;
import com.examhelper.retrieve.Retriever;
import com.examhelper.store.Db;
import com.examhelper.util.Json;
import com.examhelper.write.MemoryCompressor;
import com.examhelper.write.MemoryCompressor.SectionMemory;
import com.examhelper.write.PromptBuilder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/**
 * 生成链路：ScopeParser → Planner（预算与范围）→ Retriever（选块打包）
 * → Writer（按章循环，携带结构化跨章记忆）→ Reviewer（规则检查）→ Assembler（HTML）。
 * 未配置 LLM 时自动走离线抽取式生成，保证演示链路可跑。
 */
@Service
public class GenerateService {

    private static final Logger log = LoggerFactory.getLogger(GenerateService.class);
    private static final Pattern CITATION = Pattern.compile("\\[S(\\d+)]");

    private final Db db;
    private final LlmClient llm;
    private final GuideAssembler assembler;
    private final ExamHelperProperties props;
    private final PromptBuilder promptBuilder;
    private final java.util.concurrent.ExecutorService executor;

    public GenerateService(Db db, LlmClient llm, GuideAssembler assembler,
                           ExamHelperProperties props, PromptBuilder promptBuilder,
                           @Qualifier("generateExecutor") java.util.concurrent.ExecutorService executor) {
        this.db = db;
        this.llm = llm;
        this.assembler = assembler;
        this.props = props;
        this.promptBuilder = promptBuilder;
        this.executor = executor;
    }

    public record PlanChapter(String chapter, List<String> chunkIds, int estTokens,
                              Map<String, String> citations) {
    }

    public record Plan(String mode, List<PlanChapter> chapters) {
    }

    private record WriterOutput(String html, String memory, List<String> citations,
                                int inputTokens, int outputTokens) {
    }

    public TaskRow createTask(String courseId, String request) {
        Course course = db.getCourse(courseId);
        if (course == null) {
            throw new IllegalArgumentException("课程不存在");
        }
        List<DocumentRow> docs = db.listDocuments(courseId);
        List<ChunkRow> chunks = db.listChunks(courseId);
        List<Chapter> chapters = KnowledgeMap.build(docs, chunks);
        if (chapters.isEmpty()) {
            throw new IllegalArgumentException("课程还没有可用文本，请先导入资料（支持 pdf/ppt/pptx/doc/docx）");
        }
        PlanSpec spec = ScopeParser.parse(request, chapters.size(), props.plan().defaultDepth());
        List<Chapter> scoped = new ArrayList<>();
        for (int i = 0; i < chapters.size(); i++) {
            if (spec.includes(i + 1)) {
                scoped.add(chapters.get(i));
            }
        }
        if (scoped.isEmpty()) {
            scoped = chapters;
        }
        String mode = llm.available() ? "llm" : "offline";
        Plan plan = plan(course, scoped, request, spec);

        TaskRow task = new TaskRow(Json.id(), courseId, request, "PENDING", null,
                db.baselineTokens(courseId), null, System.currentTimeMillis(), 0,
                null, spec.depth(), spec.needPractice(), Json.write(spec), 0);
        db.insertTask(task);
        db.setTaskPlan(task.id(), planJson(plan, List.of(), spec));
        executor.submit(() -> run(task.id()));
        return task;
    }

    // ---------------- Planner ----------------

    private Plan plan(Course course, List<Chapter> chapters, String request, PlanSpec spec) {
        int budget = switch (course.type()) {
            case "PASS" -> 2500;
            case "LOOKUP" -> 1800;
            default -> props.plan().defaultBudget();
        };
        if ("deep".equals(spec.depth())) {
            budget = budget * 2;
        } else if ("brief".equals(spec.depth())) {
            budget = Math.max(800, budget / 2);
        }
        Set<String> keywords = Retriever.keywords(request);
        int maxChunks = Math.max(1, props.retrieve().maxChunksPerChapter());
        List<PlanChapter> result = new ArrayList<>();
        for (Chapter chapter : chapters) {
            Retriever.Result picked = Retriever.select(chapter.chunks(), keywords, budget, maxChunks);
            Map<String, String> citations = CitationMap.of(picked.chunks()).asMap();
            result.add(new PlanChapter(chapter.name(), picked.chunkIds(), picked.estTokens(), citations));
        }
        return new Plan(llm.available() ? "llm" : "offline", result);
    }

    private String planJson(Plan plan, List<String> warnings, PlanSpec spec) {
        ObjectNode root = Json.MAPPER.createObjectNode();
        root.put("mode", plan.mode());
        root.put("depth", spec == null ? "standard" : spec.depth());
        root.put("needPractice", spec != null && spec.needPractice());
        ArrayNode arr = root.putArray("chapters");
        for (PlanChapter c : plan.chapters()) {
            ObjectNode node = arr.addObject();
            node.put("chapter", c.chapter());
            node.put("estTokens", c.estTokens());
            node.put("chunkCount", c.chunkIds().size());
            ArrayNode ids = node.putArray("chunkIds");
            c.chunkIds().forEach(ids::add);
            ObjectNode citations = node.putObject("citations");
            c.citations().forEach(citations::put);
        }
        ArrayNode warn = root.putArray("warnings");
        warnings.forEach(warn::add);
        return Json.write(root);
    }

    private Plan parsePlan(String json) {
        JsonNode root;
        try {
            root = Json.MAPPER.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException("计划解析失败", e);
        }
        List<PlanChapter> chapters = new ArrayList<>();
        for (JsonNode node : root.path("chapters")) {
            List<String> ids = new ArrayList<>();
            node.path("chunkIds").forEach(n -> ids.add(n.asText()));
            Map<String, String> citations = new java.util.LinkedHashMap<>();
            node.path("citations").fields().forEachRemaining(e -> citations.put(e.getKey(), e.getValue().asText()));
            chapters.add(new PlanChapter(node.path("chapter").asText(), ids,
                    node.path("estTokens").asInt(), citations));
        }
        return new Plan(root.path("mode").asText("offline"), chapters);
    }

    // ---------------- 执行 ----------------

    private void run(String taskId) {
        TaskRow task = db.getTask(taskId);
        if (task == null) {
            return;
        }
        db.setTaskStatus(taskId, "RUNNING", null);
        try {
            Course course = db.getCourse(task.courseId());
            Plan plan = parsePlan(db.getTaskPlan(taskId));
            Map<String, DocumentRow> docs = new HashMap<>();
            db.listDocuments(task.courseId()).forEach(d -> docs.put(d.id(), d));

            List<SectionMemory> memories = new ArrayList<>();
            List<String> warnings = new ArrayList<>();
            int llmSections = 0;

            for (int i = 0; i < plan.chapters().size(); i++) {
                PlanChapter cp = plan.chapters().get(i);
                List<ChunkRow> chunks = resolveChunks(cp.chunkIds());
                if (chunks.isEmpty()) {
                    continue;
                }
                CitationMap citations = CitationMap.ofMap(cp.citations());
                String crossMemory = MemoryCompressor.render(memories, 1600);
                WriterOutput out = write(course, task, cp.chapter(), chunks, crossMemory,
                        docs, warnings, citations);
                if (out.inputTokens() > 0) {
                    llmSections++;
                }
                warnings.addAll(reviewHtml(cp.chapter(), out.html(), citations.size()));
                List<String> citedSlots = citedSlots(out.html());
                SectionMemory memory = MemoryCompressor.compress(cp.chapter(), out.html(),
                        out.memory(), citedSlots);
                db.insertSection(new SectionRow(Json.id(), taskId, i, cp.chapter(),
                        out.html(), memory.toJson(), out.inputTokens(), out.outputTokens()));
                memories.add(memory);
            }

            String html = assembler.assemble(course, task, db.listSections(taskId), docs, plan.chapters());
            Path out = Path.of(props.dataDir(), "output", taskId + ".html");
            Files.createDirectories(out.getParent());
            Files.writeString(out, html);

            Plan finalPlan = new Plan(llmSections > 0 ? "llm" : "offline", plan.chapters());
            db.setTaskOutput(taskId, out.toString());
            db.setTaskPlan(taskId, planJson(finalPlan, warnings, null));
            db.setTaskTokensUsed(taskId, db.totalTokens(taskId).total());
            db.setTaskStatus(taskId, "DONE", null);
            log.info("任务完成 {}，章节 {}，LLM 章节 {}，warning {}",
                    taskId, plan.chapters().size(), llmSections, warnings.size());
        } catch (Exception e) {
            log.error("生成任务失败 {}", taskId, e);
            db.setTaskStatus(taskId, "FAILED", e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private List<ChunkRow> resolveChunks(List<String> ids) {
        List<ChunkRow> chunks = new ArrayList<>();
        for (String id : ids) {
            ChunkRow c = db.getChunk(id);
            if (c != null) {
                chunks.add(c);
            }
        }
        return chunks;
    }

    // ---------------- Writer ----------------

    private WriterOutput write(Course course, TaskRow task, String chapter, List<ChunkRow> chunks,
                               String crossMemory, Map<String, DocumentRow> docs,
                               List<String> warnings, CitationMap citations) {
        if (llm.available()) {
            try {
                PromptBuilder.Prompt prompt = promptBuilder.build(course, task.request(), chapter,
                        task.depth() == null ? "standard" : task.depth(), task.needPractice(),
                        false, chunks, docs, citations, crossMemory,
                        "LOOKUP".equals(course.type()));
                LlmClient.LlmResult result = llm.chat(task.id(), "Writer", chapter, "pro",
                        prompt.system(), prompt.user(), true, props.write().maxOutputTokens());
                WriterOutput parsed = parseWriter(result.content());
                return new WriterOutput(sanitize(parsed.html()), parsed.memory(), parsed.citations(),
                        result.promptTokens(), result.completionTokens());
            } catch (Exception e) {
                log.warn("章节「{}」LLM 生成失败，降级为离线抽取：{}", chapter, e.toString());
                warnings.add("章节「" + chapter + "」LLM 生成失败，已降级为离线摘要");
            }
        }
        return offline(chapter, chunks, docs);
    }

    private WriterOutput parseWriter(String content) {
        JsonNode node = com.examhelper.llm.SchemaValidator.parseObject(content);
        String html = node.path("html").asText("");
        String memory = node.path("memory").asText("");
        List<String> citations = new ArrayList<>();
        node.path("citations").forEach(n -> citations.add(n.asText()));
        if (html.isBlank()) {
            throw new IllegalStateException("模型返回的 html 为空");
        }
        if (memory.length() > 300) {
            memory = memory.substring(0, 300);
        }
        return new WriterOutput(html, memory, citations, 0, 0);
    }

    private WriterOutput offline(String chapter, List<ChunkRow> chunks,
                                 Map<String, DocumentRow> docs) {
        StringBuilder html = new StringBuilder();
        html.append("<h2>").append(esc(chapter)).append("</h2>");
        html.append("<p class=\"chapter-lead\">本章依据 ")
                .append(chunks.size()).append(" 个材料片段整理，标注出处可回溯原文。</p>");
        List<String> titles = new ArrayList<>();
        List<String> citations = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            ChunkRow c = chunks.get(i);
            String title = firstLine(c.text());
            if (title.length() < 2) {
                title = c.summary();
            }
            if (title.length() > 60) {
                title = title.substring(0, 60);
            }
            titles.add(title);
            String slot = "S" + (i + 1);
            citations.add(slot);
            String priority = c.priority() == null ? "了解" : c.priority();
            html.append("\n<article class=\"topic\" data-priority=\"").append(priority).append("\">");
            html.append("\n<h3>").append(esc(title)).append("</h3>");
            html.append("\n<p>").append(badge(priority)).append("</p>");
            List<String> points = keyPoints(c.text());
            if (!points.isEmpty()) {
                html.append("\n<ul>");
                for (String p : points) {
                    html.append("<li>").append(esc(p)).append("</li>");
                }
                html.append("</ul>");
            }
            String summary = c.summary();
            if (summary != null && !summary.isBlank()) {
                html.append("\n<p class=\"note\">").append(esc(summary)).append("</p>");
            }
            html.append("\n<p class=\"source-line\">[").append(slot).append("]</p>");
            html.append("\n</article>");
        }
        String memory = chapter + "：" + String.join("；",
                titles.subList(0, Math.min(3, titles.size())));
        if (memory.length() > 150) {
            memory = memory.substring(0, 150);
        }
        return new WriterOutput(html.toString(), memory, citations, 0, 0);
    }

    private static String badge(String priority) {
        String cls = switch (priority) {
            case "必会" -> "must";
            case "常考" -> "often";
            case "查表定位" -> "lookup";
            default -> "know";
        };
        return "<span class=\"badge " + cls + "\">" + priority + "</span>";
    }

    private static String firstLine(String text) {
        if (text == null) {
            return "";
        }
        for (String line : text.split("\n")) {
            String s = line.strip();
            if (s.length() >= 2) {
                return s;
            }
        }
        return "";
    }

    private static List<String> keyPoints(String text) {
        List<String> points = new ArrayList<>();
        if (text == null) {
            return points;
        }
        for (String raw : text.split("\n")) {
            String line = raw.strip();
            if (line.length() >= 8 && line.length() <= 80 && !points.contains(line)) {
                points.add(line);
            }
            if (points.size() >= 4) {
                break;
            }
        }
        if (points.isEmpty()) {
            String compact = text.replaceAll("\\s+", "");
            int start = 0;
            for (int i = 0; i < compact.length() && points.size() < 3; i++) {
                char ch = compact.charAt(i);
                if ((ch == '。' || ch == '；' || ch == '.') && i - start >= 8) {
                    points.add(compact.substring(start, i + 1));
                    start = i + 1;
                }
            }
        }
        return points;
    }

    private static List<String> citedSlots(String html) {
        List<String> slots = new ArrayList<>();
        Matcher m = CITATION.matcher(html == null ? "" : html);
        while (m.find()) {
            slots.add("S" + m.group(1));
        }
        return slots;
    }

    // ---------------- Reviewer（规则） ----------------

    private List<String> reviewHtml(String chapter, String html, int materialCount) {
        List<String> warnings = new ArrayList<>();
        Matcher m = CITATION.matcher(html);
        Set<Integer> used = new HashSet<>();
        while (m.find()) {
            used.add(Integer.parseInt(m.group(1)));
        }
        if (used.isEmpty()) {
            warnings.add("章节「" + chapter + "」没有任何出处引用");
        }
        for (int idx : used) {
            if (idx < 1 || idx > materialCount) {
                warnings.add("章节「" + chapter + "」引用了不存在的材料 S" + idx);
            }
        }
        return warnings;
    }

    // ---------------- 安全与转义 ----------------

    static String sanitize(String html) {
        String out = html == null ? "" : html;
        out = out.replaceAll("(?is)<script[^>]*>.*?</script>", "");
        out = out.replaceAll("(?is)<iframe[^>]*>.*?</iframe>", "");
        out = out.replaceAll("(?is)<iframe[^>]*/>", "");
        out = out.replaceAll("(?i)\\son\\w+\\s*=\\s*\"[^\"]*\"", "");
        out = out.replaceAll("(?i)\\son\\w+\\s*=\\s*'[^']*'", "");
        out = out.replaceAll("(?i)javascript:", "");
        out = out.replaceAll("(?i)https?://", "");
        return out;
    }

    static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;");
    }
}