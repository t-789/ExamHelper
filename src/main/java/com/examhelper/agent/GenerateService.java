package com.examhelper.agent;

import com.examhelper.agent.KnowledgeMap.Chapter;
import com.examhelper.billing.QuotaService;
import com.examhelper.billing.StopReasonArbiter;
import com.examhelper.config.ExamHelperProperties;
import com.examhelper.llm.LlmClient;

import com.examhelper.model.DomainEnums.StopReason;
import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.Course;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.ReviewFindingRow;
import com.examhelper.model.Models.SectionRow;
import com.examhelper.model.Models.TaskRow;
import com.examhelper.plan.PlanSpec;
import com.examhelper.plan.ScopeParser;
import com.examhelper.retrieve.CitationMap;
import com.examhelper.retrieve.Retriever;
import com.examhelper.review.LlmReviewer;
import com.examhelper.review.ReviewFinding;
import com.examhelper.review.ReviewRules;
import com.examhelper.store.Db;
import com.examhelper.util.Json;
import com.examhelper.web.ApiException;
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
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/**
 * 生成链路：ScopeParser → Planner（预算与范围）→ Retriever（选块打包）
 * → Writer（按章循环，携带结构化跨章记忆）→ Reviewer（规则 + LLM 复核 + 单次打回）
 * → Assembler（HTML）。
 * 未配置 LLM 时自动走离线抽取式生成，保证演示链路可跑。
 */
@Service
public class GenerateService {

    private static final Logger log = LoggerFactory.getLogger(GenerateService.class);
    private static final Pattern CITATION = Pattern.compile("\\[S(\\d+)]");

    private final Db db;
    private final LlmClient llm;
    private final LlmReviewer llmReviewer;
    private final GuideAssembler assembler;
    private final ExamHelperProperties props;
    private final PromptBuilder promptBuilder;
    private final QuotaService quotaService;
    private final StopReasonArbiter arbiter;
    private final java.util.concurrent.ExecutorService executor;

    public GenerateService(Db db, LlmClient llm, LlmReviewer llmReviewer, GuideAssembler assembler,
                           ExamHelperProperties props, PromptBuilder promptBuilder,
                           QuotaService quotaService, StopReasonArbiter arbiter,
                           @Qualifier("generateExecutor") java.util.concurrent.ExecutorService executor) {
        this.db = db;
        this.llm = llm;
        this.llmReviewer = llmReviewer;
        this.assembler = assembler;
        this.props = props;
        this.promptBuilder = promptBuilder;
        this.quotaService = quotaService;
        this.arbiter = arbiter;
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
        for (Chapter chapter : chapters) {
            int number = KnowledgeMap.chapterNumber(chapter.name());
            if (spec.allChapters() || (number > 0 && spec.includes(number))) {
                scoped.add(chapter);
            }
        }
        if (scoped.isEmpty()) {
            scoped = chapters;
        }
        quotaService.requireMin(db.getCourseOwner(courseId));
        String mode = llm.available() ? "llm" : "offline";
        Plan plan = plan(course, scoped, request, spec);

        TaskRow task = new TaskRow(Json.id(), courseId, request, "PENDING", null,
                db.baselineTokens(courseId), null, System.currentTimeMillis(), 0,
                null, spec.depth(), spec.needPractice(), Json.write(spec), 0, null);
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
        int maxChunks = maxChunksForDepth(props.retrieve().maxChunksPerChapter(), spec.depth());
        List<PlanChapter> result = new ArrayList<>();
        for (Chapter chapter : chapters) {
            Retriever.Result picked = Retriever.select(chapter.chunks(), keywords, budget, maxChunks);
            Map<String, String> citations = CitationMap.of(picked.chunks()).asMap();
            result.add(new PlanChapter(chapter.name(), picked.chunkIds(), picked.estTokens(), citations));
        }
        return new Plan(llm.available() ? "llm" : "offline", result);
    }

    /** 每章块数上限随深度自适应：deep=3×基准，brief=基准/2，standard=基准。 */
    static int maxChunksForDepth(int base, String depth) {
        int safeBase = Math.max(1, base);
        if ("deep".equals(depth)) {
            return safeBase * 3;
        }
        if ("brief".equals(depth)) {
            return Math.max(1, safeBase / 2);
        }
        return safeBase;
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
            String ownerId = db.getCourseOwner(task.courseId());
            Plan plan = parsePlan(db.getTaskPlan(taskId));
            Map<String, DocumentRow> docs = new HashMap<>();
            db.listDocuments(task.courseId()).forEach(d -> docs.put(d.id(), d));

            List<SectionMemory> memories = new ArrayList<>();
            List<String> warnings = new ArrayList<>();
            int llmSections = 0;
            int rewriteCount = db.getTaskRewriteCount(taskId);
            int maxRewrite = props.review() == null ? 0 : Math.max(0, props.review().maxRewrite());
            boolean partial = false;
            String stopReason = null;

            for (int i = 0; i < plan.chapters().size(); i++) {
                String candidate = taskStopCandidate(taskId, ownerId);
                if (candidate != null) {
                    partial = true;
                    stopReason = candidate;
                    warnings.add(stopWarning(candidate));
                    recordStopEvent(taskId, candidate);
                    break;
                }
                PlanChapter cp = plan.chapters().get(i);
                List<ChunkRow> chunks = resolveChunks(cp.chunkIds());
                if (chunks.isEmpty()) {
                    continue;
                }
                CitationMap citations = CitationMap.ofMap(cp.citations());
                String crossMemory = MemoryCompressor.render(memories, 1600);
                PromptBuilder.Prompt prompt = promptBuilder.build(course, task.request(),
                        cp.chapter(), task.depth() == null ? "standard" : task.depth(),
                        task.needPractice(), false, chunks, docs, citations, crossMemory,
                        "LOOKUP".equals(course.type()));

                WriterOutput out = write(ownerId, task, cp.chapter(), prompt, chunks, docs,
                        citations, warnings);
                if (out.inputTokens() > 0) {
                    llmSections++;
                }

                List<ReviewFinding> ruleFindings = ReviewRules.check(cp.chapter(), out.html(),
                        cp.citations(), db::getChunk, db::getDocument);
                List<ReviewFinding> llmFindings = llmReview(ownerId, taskId, cp.chapter(),
                        out.html(), cp.citations());
                List<ReviewFinding> firstFindings = new ArrayList<>(ruleFindings);
                firstFindings.addAll(llmFindings);
                List<ReviewFindingRow> firstRows = persistFindings(taskId, cp.chapter(),
                        firstFindings);

                boolean rewritten = false;
                if (hasFatal(firstFindings) && rewriteCount < maxRewrite) {
                    rewriteCount++;
                    db.setTaskRewriteCount(taskId, rewriteCount);
                    WriterOutput rewrittenOut = rewrite(ownerId, task, cp.chapter(), prompt,
                            firstFindings, warnings);
                    if (rewrittenOut != null) {
                        out = rewrittenOut;
                        rewritten = true;
                        List<ReviewFinding> after = ReviewRules.check(cp.chapter(), out.html(),
                                cp.citations(), db::getChunk, db::getDocument);
                        resolveDisappeared(firstRows, after);
                        persistNew(taskId, cp.chapter(), after, firstRows);
                        long remaining = after.stream().filter(ReviewFinding::fatal).count();
                        warnings.add("章节「" + cp.chapter() + "」存在致命质检问题，已自动重写一次"
                                + (remaining > 0 ? "，仍有 " + remaining + " 项未解决" : "，已修复"));
                        db.insertTaskEvent(taskId, "REVIEW", "OK", "REWRITTEN", 0);
                    }
                }

                List<String> citedSlots = citedSlots(out.html());
                SectionMemory memory = MemoryCompressor.compress(cp.chapter(), out.html(),
                        out.memory(), citedSlots);
                db.insertSection(new SectionRow(Json.id(), taskId, i, cp.chapter(),
                        out.html(), memory.toJson(), out.inputTokens(), out.outputTokens()));
                db.markSectionReview(taskId, i, rewritten);
                memories.add(memory);
            }

            if (!partial) {
                String candidate = db.pendingTaskStopReason(taskId);
                if (candidate != null) {
                    partial = true;
                    stopReason = candidate;
                    warnings.add(stopWarning(candidate));
                    recordStopEvent(taskId, candidate);
                }
            }

            String html = assembler.assemble(course, task, db.listSections(taskId), docs, plan.chapters());
            Path out = Path.of(props.dataDir(), "output", taskId + ".html");
            Files.createDirectories(out.getParent());
            Files.writeString(out, html);

            Plan finalPlan = new Plan(llmSections > 0 ? "llm" : "offline", plan.chapters());
            db.setTaskOutput(taskId, out.toString());
            PlanSpec finalSpec = ScopeParser.parse(task.request(), plan.chapters().size(),
                    task.depth() == null ? props.plan().defaultDepth() : task.depth());
            db.setTaskPlan(taskId, planJson(finalPlan, warnings, finalSpec));
            int tokensUsed = db.totalTokens(taskId).total();
            db.setTaskTokensUsed(taskId, tokensUsed);
            String finalStatus = partial ? "PARTIAL" : "DONE";
            db.finishTask(taskId, finalStatus, null, stopReason, tokensUsed,
                    System.currentTimeMillis());
            log.info("任务完成 {}，状态 {}，章节 {}，LLM 章节 {}，warning {}",
                    taskId, finalStatus, plan.chapters().size(), llmSections, warnings.size());
        } catch (Exception e) {
            log.error("生成任务失败 {}", taskId, e);
            db.finishTask(taskId, "FAILED",
                    e.getMessage() == null ? e.toString() : e.getMessage(), null,
                    db.totalTokens(taskId).total(), System.currentTimeMillis());
        }
    }

    /** 章节边界统一仲裁入口：用户停止优先，其次预算，最后共享日额度。 */
    private String taskStopCandidate(String taskId, String ownerId) {
        String pending = db.pendingTaskStopReason(taskId);
        if (pending != null) {
            return pending;
        }
        StopReason requested = null;
        if (db.isTaskCancelRequested(taskId)) {
            requested = StopReason.USER_STOPPED;
        } else if (quotaService.taskBudgetExceeded(taskId)) {
            requested = StopReason.BUDGET_EXHAUSTED;
        } else {
            try {
                quotaService.requireMin(ownerId);
            } catch (ApiException e) {
                requested = StopReason.QUOTA_EXHAUSTED;
            }
        }
        if (requested == null) {
            return null;
        }
        arbiter.requestTaskStop(taskId, requested);
        return db.pendingTaskStopReason(taskId);
    }

    private static String stopWarning(String reason) {
        return switch (reason) {
            case "USER_STOPPED" -> "用户已停止生成，后续章节未生成";
            case "BUDGET_EXHAUSTED" -> "已达到单任务 token 预算，后续章节未生成";
            default -> "今日额度不足，后续章节未生成";
        };
    }

    private void recordStopEvent(String taskId, String reason) {
        switch (reason) {
            case "USER_STOPPED" ->
                    db.insertTaskEvent(taskId, "CANCEL", "WARN", "USER_STOPPED", 0);
            case "BUDGET_EXHAUSTED" ->
                    db.insertTaskEvent(taskId, "QUOTA", "WARN", "TASK_BUDGET_EXCEEDED", 0);
            default ->
                    db.insertTaskEvent(taskId, "QUOTA", "WARN", "DAILY_QUOTA_EXCEEDED", 0);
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

    // ---------------- Reviewer ----------------

    private List<ReviewFinding> llmReview(String ownerId, String taskId, String chapter, String html,
                                          Map<String, String> slotToChunk) {
        if (!reviewLlmEnabled()) {
            return List.of();
        }
        try {
            List<ReviewFinding> findings = llmReviewer.review(ownerId, taskId, chapter, html,
                    slotToChunk, db::getChunk, db::getDocument,
                    props.review().contextChars(), severeRules());
            db.insertTaskEvent(taskId, "REVIEW", "OK", "LLM_REVIEWED", 0);
            return findings;
        } catch (Exception e) {
            log.warn("章节「{}」LLM 复核失败，跳过复核：{}", chapter, e.toString());
            db.insertTaskEvent(taskId, "REVIEW", "WARN",
                    "LLM_REVIEW_FAILED: " + abbreviate(e.getMessage()), 0);
            return List.of();
        }
    }

    private boolean reviewLlmEnabled() {
        return props.review() != null && props.review().llmEnabled()
                && llmReviewer != null && llmReviewer.available();
    }

    private Set<String> severeRules() {
        String raw = props.review() == null ? null : props.review().llmSevereRules();
        Set<String> rules = new HashSet<>();
        if (raw != null) {
            for (String part : raw.split(",")) {
                String value = part.strip().toUpperCase(Locale.ROOT);
                if (!value.isEmpty()) {
                    rules.add(value);
                }
            }
        }
        return rules;
    }

    private static boolean hasFatal(List<ReviewFinding> findings) {
        return findings.stream().anyMatch(ReviewFinding::fatal);
    }

    private List<ReviewFindingRow> persistFindings(String taskId, String chapter,
                                                   List<ReviewFinding> findings) {
        if (findings.isEmpty()) {
            return List.of();
        }
        return db.inTransaction(() -> {
            List<ReviewFindingRow> rows = new ArrayList<>();
            long now = System.currentTimeMillis();
            for (ReviewFinding f : findings) {
                ReviewFindingRow row = new ReviewFindingRow(Json.id(), taskId, chapter, f.rule(),
                        f.severity(), f.slot(), f.message(), f.source(), false, now);
                db.insertReviewFinding(row);
                rows.add(row);
            }
            return rows;
        });
    }

    /** 重写后只重跑规则质检，因此仅对 RULE 来源判定是否已消失；LLM 项保持未解决。 */
    private void resolveDisappeared(List<ReviewFindingRow> firstRows, List<ReviewFinding> after) {
        Set<String> live = after.stream().map(ReviewFinding::identity).collect(Collectors.toSet());
        for (ReviewFindingRow row : firstRows) {
            if (!ReviewFinding.RULE.equals(row.source())) {
                continue;
            }
            if (!live.contains(rowIdentity(row))) {
                db.resolveFinding(row.id());
            }
        }
    }

    private void persistNew(String taskId, String chapter, List<ReviewFinding> after,
                            List<ReviewFindingRow> firstRows) {
        Set<String> known = firstRows.stream()
                .filter(row -> ReviewFinding.RULE.equals(row.source()))
                .map(GenerateService::rowIdentity)
                .collect(Collectors.toSet());
        List<ReviewFinding> fresh = after.stream()
                .filter(f -> !known.contains(f.identity()))
                .toList();
        persistFindings(taskId, chapter, fresh);
    }

    private static String rowIdentity(ReviewFindingRow row) {
        return row.rule() + "|" + (row.slot() == null || row.slot().isBlank()
                ? row.message() : row.slot());
    }

    private static String abbreviate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 200 ? s.substring(0, 200) + "…" : s;
    }

    // ---------------- Writer ----------------

    private WriterOutput write(String ownerId, TaskRow task, String chapter,
                               PromptBuilder.Prompt prompt, List<ChunkRow> chunks,
                               Map<String, DocumentRow> docs, CitationMap citations,
                               List<String> warnings) {
        if (llm.available()) {
            try {
                LlmClient.LlmResult result = llm.chat(ownerId, task.id(), "Writer", chapter, "pro",
                        prompt.system(), prompt.user(), true, props.write().maxOutputTokens());
                WriterOutput parsed = parseWriter(result.content());
                return new WriterOutput(sanitize(parsed.html()), parsed.memory(), parsed.citations(),
                        result.promptTokens(), result.completionTokens());
            } catch (Exception e) {
                log.warn("章节「{}」LLM 生成失败，降级为离线抽取：{}", chapter, e.toString());
                warnings.add("章节「" + chapter + "」LLM 生成失败，已降级为离线摘要");
            }
        }
        return offline(chapter, chunks, docs, citations);
    }

    /** 打回只追加"修正要求 + 致命问题清单"，不重发历史或其他章材料。 */
    private WriterOutput rewrite(String ownerId, TaskRow task, String chapter,
                                 PromptBuilder.Prompt prompt, List<ReviewFinding> findings,
                                 List<String> warnings) {
        StringBuilder fix = new StringBuilder();
        fix.append("\n\n【修正要求】\n上一版存在下列致命问题，必须逐条修正，");
        fix.append("并保持同样的 JSON 结构（html/memory/citations）：\n");
        for (ReviewFinding f : findings) {
            if (f.fatal()) {
                fix.append("- ").append(f.rule()).append("：").append(f.message()).append("\n");
            }
        }
        try {
            LlmClient.LlmResult result = llm.chat(ownerId, task.id(), "Writer", chapter, "pro",
                    prompt.system(), prompt.user() + fix, true, props.write().maxOutputTokens());
            WriterOutput parsed = parseWriter(result.content());
            return new WriterOutput(sanitize(parsed.html()), parsed.memory(), parsed.citations(),
                    result.promptTokens(), result.completionTokens());
        } catch (Exception e) {
            log.warn("章节「{}」重写失败，保留首版：{}", chapter, e.toString());
            warnings.add("章节「" + chapter + "」重写失败，保留首版内容");
            return null;
        }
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
                                 Map<String, DocumentRow> docs, CitationMap citations) {
        StringBuilder html = new StringBuilder();
        html.append("<h2>").append(esc(chapter)).append("</h2>");
        html.append("<p class=\"chapter-lead\">本章依据 ")
                .append(chunks.size()).append(" 个材料片段整理，标注出处可回溯原文。</p>");
        List<String> titles = new ArrayList<>();
        List<String> cited = new ArrayList<>();
        for (ChunkRow c : chunks) {
            String slot = citations.slot(c.id());
            if (slot == null) {
                continue;
            }
            String title = firstLine(c.text());
            if (title.length() < 2) {
                title = c.summary();
            }
            if (title.length() > 60) {
                title = title.substring(0, 60);
            }
            titles.add(title);
            cited.add(slot);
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
        return new WriterOutput(html.toString(), memory, cited, 0, 0);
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