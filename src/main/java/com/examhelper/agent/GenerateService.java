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
import com.examhelper.model.Models.PracticeRequirement;
import com.examhelper.model.Models.ReviewFindingRow;
import com.examhelper.model.Models.SectionRow;
import com.examhelper.model.Models.TaskRow;
import com.examhelper.model.Models.WriterPractice;
import com.examhelper.index.CourseIndexConsistencyService;
import com.examhelper.plan.PlanSpec;
import com.examhelper.plan.PracticePlanner;
import com.examhelper.plan.ScopeParser;
import com.examhelper.practice.CrossChapterReuseService;
import com.examhelper.practice.PracticeGenerationService;
import com.examhelper.practice.PracticeRepository;
import com.examhelper.retrieve.CitationMap;
import com.examhelper.retrieve.Retriever;
import com.examhelper.review.LlmReviewer;
import com.examhelper.review.PracticeReviewRules;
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
import java.util.LinkedHashMap;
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
    private final PracticeGenerationService practiceGeneration;
    private final PracticeRepository practiceRepository;
    private final CrossChapterReuseService crossChapterReuse;
    private final PracticeReviewRules practiceReviewRules = new PracticeReviewRules();
    private final java.util.concurrent.ExecutorService executor;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private CourseIndexConsistencyService consistencyService;

    public GenerateService(Db db, LlmClient llm, LlmReviewer llmReviewer, GuideAssembler assembler,
                           ExamHelperProperties props, PromptBuilder promptBuilder,
                           QuotaService quotaService, StopReasonArbiter arbiter,
                           PracticeGenerationService practiceGeneration,
                           PracticeRepository practiceRepository,
                           CrossChapterReuseService crossChapterReuse,
                           @Qualifier("generateExecutor") java.util.concurrent.ExecutorService executor) {
        this.db = db;
        this.llm = llm;
        this.llmReviewer = llmReviewer;
        this.assembler = assembler;
        this.props = props;
        this.promptBuilder = promptBuilder;
        this.quotaService = quotaService;
        this.arbiter = arbiter;
        this.practiceGeneration = practiceGeneration;
        this.practiceRepository = practiceRepository;
        this.crossChapterReuse = crossChapterReuse;
        this.executor = executor;
    }

    public record PlanChapter(String chapter, List<String> chunkIds, int estTokens,
                              Map<String, String> citations, String depth, int practiceCount) {
    }

    public record Plan(String mode, List<PlanChapter> chapters) {
    }

    private record WriterOutput(String html, String memory, List<String> citations,
                                List<WriterPractice> practices, int inputTokens, int outputTokens) {
        private WriterOutput(String html, String memory, List<String> citations,
                             int inputTokens, int outputTokens) {
            this(html, memory, citations, List.of(), inputTokens, outputTokens);
        }
    }

    public TaskRow createTask(String courseId, String request) {
        Course course = db.getCourse(courseId);
        if (course == null) {
            throw new IllegalArgumentException("课程不存在");
        }
        if (consistencyService != null) {
            consistencyService.requireCanGenerate(courseId);
        }
        var indexJob = db.currentIndexJob(courseId);
        if (indexJob == null || !"DONE".equals(indexJob.status())) {
            String state = indexJob == null ? "尚未建立索引" : switch (indexJob.status()) {
                case "RUNNING" -> "索引正在处理中";
                case "PARTIAL" -> "索引未完整完成";
                case "FAILED" -> "上次索引失败";
                default -> "索引尚未完成";
            };
            throw new IllegalArgumentException("资料" + state + "，请先在课程页完成索引后再生成复习资料");
        }
        List<DocumentRow> docs = db.listDocuments(courseId);
        List<ChunkRow> chunks = db.listChunks(courseId);
        List<Chapter> chapters = KnowledgeMap.buildReview(docs, chunks);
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
        if (!llm.available() && !testFallback()) {
            throw new ApiException(503, "LLM_UNAVAILABLE", "模型服务不可用");
        }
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
        Set<String> keywords = Retriever.keywords(request);
        int baseChunks = Math.max(1, props.retrieve().maxChunksPerChapter());
        Map<String, Integer> practiceByChapter = allocatePractice(spec, chapters);
        List<PlanChapter> result = new ArrayList<>();
        for (Chapter chapter : chapters) {
            String depth = chapterDepth(spec, chapter.name());
            int budget = budgetFor(course, depth);
            int maxChunks = maxChunksForDepth(baseChunks, depth);
            Retriever.Result picked = Retriever.select(chapter.chunks(), keywords, budget, maxChunks);
            Map<String, String> citations = CitationMap.of(picked.chunks()).asMap();
            result.add(new PlanChapter(chapter.name(), picked.chunkIds(), picked.estTokens(),
                    citations, depth, practiceByChapter.getOrDefault(chapter.name(), 0)));
        }
        return new Plan(llm.available() ? "llm" : "offline", result);
    }

    private int budgetFor(Course course, String depth) {
        int budget = switch (course.type()) {
            case "PASS" -> 2500;
            case "LOOKUP" -> 1800;
            default -> props.plan().defaultBudget();
        };
        if ("deep".equals(depth)) {
            return budget * 2;
        }
        if ("brief".equals(depth)) {
            return Math.max(800, budget / 2);
        }
        return budget;
    }

    /** 有详细范围时全部章节仍生成：detail 章 deep，其余 standard；无 detail 沿用整体深度。 */
    static String chapterDepth(PlanSpec spec, String chapterName) {
        if (spec.detailIndexes() == null || spec.detailIndexes().isEmpty()) {
            return spec.depth();
        }
        int number = KnowledgeMap.chapterNumber(chapterName);
        return spec.detailIndexes().contains(number) ? "deep" : "standard";
    }

    /** 题量分配：每章固定题量优先；总数按章均分，余数优先给详细章节。 */
    static Map<String, Integer> allocatePractice(PlanSpec spec, List<Chapter> chapters) {
        Map<String, Integer> result = new java.util.LinkedHashMap<>();
        if (chapters == null || chapters.isEmpty()) {
            return result;
        }
        if (spec.practicePerChapter() > 0) {
            int count = spec.practicePerChapter();
            for (Chapter chapter : chapters) {
                result.put(chapter.name(), count);
            }
            return result;
        }
        int total = Math.max(0, spec.practiceTotal());
        if (total <= 0) {
            return result;
        }
        int base = total / chapters.size();
        int remainder = total % chapters.size();
        List<Chapter> order = new ArrayList<>(chapters);
        order.sort(java.util.Comparator.comparingInt(chapter -> {
            int number = KnowledgeMap.chapterNumber(chapter.name());
            return spec.detailIndexes() != null && spec.detailIndexes().contains(number) ? 0 : 1;
        }));
        for (int i = 0; i < order.size(); i++) {
            int count = base + (i < remainder ? 1 : 0);
            if (count > 0) {
                result.put(order.get(i).name(), count);
            }
        }
        return result;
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
            node.put("depth", c.depth());
            node.put("practiceCount", c.practiceCount());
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
                    node.path("estTokens").asInt(), citations, node.path("depth").asText("standard"),
                    node.path("practiceCount").asInt(0)));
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
            PlanSpec spec = ScopeParser.parse(task.request(), plan.chapters().size(),
                    task.depth() == null ? props.plan().defaultDepth() : task.depth());
            Map<String, PracticeRequirement> requirements = new PracticePlanner().plan(spec,
                    plan.chapters().stream().map(PlanChapter::chapter).toList(),
                    number -> spec.detailIndexes() != null && spec.detailIndexes().contains(number));
            boolean practiceAllowed = !"LOOKUP".equals(course.type()) && !spec.formulaOnly();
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
                PracticeRequirement requirement = practiceAllowed
                        ? requirements.getOrDefault(cp.chapter(), PracticeRequirement.none())
                        : PracticeRequirement.none();
                PracticeGenerationService.Pack pack = practiceGeneration.pack(task.courseId(),
                        cp.chapter(), requirement, taskId);
                CitationMap citations = CitationMap.ofMap(cp.citations());
                String crossMemory = MemoryCompressor.render(memories, 1600);
                PromptBuilder.Prompt prompt = promptBuilder.build(course, task.request(),
                        cp.chapter(), cp.depth() == null ? "standard" : cp.depth(),
                        requirement, false, chunks, docs, citations, crossMemory,
                        "LOOKUP".equals(course.type()), pack.materials());

                WriterOutput out = write(ownerId, task, cp.chapter(), prompt, chunks, docs,
                        citations, warnings);
                if (out.inputTokens() > 0) {
                    llmSections++;
                }

                List<ReviewFinding> firstFindings = new ArrayList<>(ReviewRules.check(cp.chapter(),
                        out.html(), cp.citations(), db::getChunk, db::getDocument));
                firstFindings.addAll(practiceReviewRules.check(cp.chapter(), requirement,
                        out.practices(), pack.unitsBySlot(), false));
                firstFindings.addAll(llmReview(ownerId, taskId, cp.chapter(), out.html(),
                        cp.citations()));
                List<ReviewFindingRow> firstRows = persistFindings(taskId, cp.chapter(),
                        firstFindings);

                boolean rewritten = false;
                if (hasFatal(firstFindings) && maxRewrite > 0) {
                    rewriteCount++;
                    db.setTaskRewriteCount(taskId, rewriteCount);
                    WriterOutput rewrittenOut = rewrite(ownerId, task, cp.chapter(), prompt,
                            firstFindings, warnings);
                    if (rewrittenOut != null) {
                        out = rewrittenOut;
                        rewritten = true;
                        List<ReviewFinding> after = new ArrayList<>(ReviewRules.check(cp.chapter(),
                                out.html(), cp.citations(), db::getChunk, db::getDocument));
                        after.addAll(practiceReviewRules.check(cp.chapter(), requirement,
                                out.practices(), pack.unitsBySlot(), false));
                        resolveDisappeared(firstRows, after);
                        persistNew(taskId, cp.chapter(), after, firstRows);
                        long remaining = after.stream().filter(ReviewFinding::fatal).count();
                        warnings.add("章节「" + cp.chapter() + "」存在致命质检问题，已自动重写一次"
                                + (remaining > 0 ? "，仍有 " + remaining + " 项未解决" : "，已修复"));
                        db.insertTaskEvent(taskId, "REVIEW", "OK", "REWRITTEN", 0);
                    }
                }

                List<WriterPractice> delivered = new ArrayList<>(out.practices());
                Map<String, com.examhelper.model.Models.QuestionUnit> allUnits =
                        new HashMap<>(pack.unitsBySlot());
                List<PracticeRepository.BatchItem> reuse = new ArrayList<>();
                if (requirement.minimum() > 0 && delivered.size() < requirement.minimum()) {
                    reuse = crossChapterReuse.supplement(taskId, cp.chapter(), requirement,
                            delivered.size());
                    for (PracticeRepository.BatchItem item : reuse) {
                        delivered.add(item.practice());
                        for (String slot : item.practice().pSlots()) {
                            String unitId = item.slotTargets().get(slot);
                            if (unitId != null) {
                                com.examhelper.model.Models.QuestionUnit unit =
                                        practiceRepository.getUnit(unitId);
                                if (unit != null) {
                                    allUnits.put(slot, unit);
                                }
                            }
                        }
                    }
                    if (!reuse.isEmpty()) {
                        warnings.add("章节「" + cp.chapter() + "」最低题量不足，已跨章复用 "
                                + reuse.size() + " 道已交付题库题");
                    }
                }
                List<ReviewFinding> practiceFinal = practiceReviewRules.check(cp.chapter(),
                        requirement, delivered, allUnits, false);
                persistNew(taskId, cp.chapter(), practiceFinal, firstRows);
                practiceFinal.stream().filter(ReviewFinding::fatal)
                        .findFirst().ifPresent(finding -> warnings.add("章节「" + cp.chapter()
                                + "」仍有未解决配题质检：" + finding.rule()));

                List<PracticeRepository.BatchItem> items = new ArrayList<>();
                for (WriterPractice practice : out.practices()) {
                    String familyId = null;
                    Map<String, String> targets = new LinkedHashMap<>();
                    for (String slot : practice.pSlots()) {
                        com.examhelper.model.Models.QuestionUnit unit = pack.unitsBySlot().get(slot);
                        if (unit != null) {
                            targets.put(slot, unit.unitId());
                            if (familyId == null) {
                                familyId = unit.familyId();
                            }
                        }
                    }
                    for (String slot : practice.sSlots()) {
                        String chunkId = cp.citations().get(slot);
                        if (chunkId != null) {
                            targets.put(slot, chunkId);
                        }
                    }
                    items.add(new PracticeRepository.BatchItem(practice, familyId, targets,
                            false, null, null));
                }
                items.addAll(reuse);

                List<String> citedSlots = citedSlots(out.html());
                SectionMemory memory = MemoryCompressor.compress(cp.chapter(), out.html(),
                        out.memory(), citedSlots);
                SectionRow section = new SectionRow(Json.id(), taskId, i, cp.chapter(),
                        out.html(), memory.toJson(), out.inputTokens(), out.outputTokens());
                practiceRepository.commitChapter(taskId,
                        new PracticeRepository.ChapterCommit(section, i, pack.retrievalStatus(),
                                pack.latencyMs(), rewritten,
                                (int) practiceFinal.stream().filter(ReviewFinding::fatal).count(),
                                items));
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
            String errorCode = e instanceof com.examhelper.llm.ModelLimitException limit
                    ? limit.errorCode()
                    : (e instanceof com.examhelper.llm.LlmUnavailableException
                    ? "LLM_UNAVAILABLE" : "TASK_FAILED");
            log.error("生成任务失败 {} code={}", taskId, errorCode, e);
            db.finishTask(taskId, "FAILED",
                    e.getMessage() == null ? e.toString() : e.getMessage(), null,
                    db.totalTokens(taskId).total(), System.currentTimeMillis());
            db.setTaskErrorCode(taskId, errorCode);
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
        } else {
            try {
                quotaService.requireMin(ownerId);
            } catch (ApiException e) {
                requested = "SERVER_QUOTA_EXCEEDED".equals(e.code())
                        ? StopReason.SERVER_QUOTA_EXHAUSTED : StopReason.QUOTA_EXHAUSTED;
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
            case "SERVER_QUOTA_EXHAUSTED" -> "服务器今日总额度不足，后续章节未生成";
            default -> "用户今日额度不足，后续章节未生成";
        };
    }

    private void recordStopEvent(String taskId, String reason) {
        switch (reason) {
            case "USER_STOPPED" ->
                    db.insertTaskEvent(taskId, "CANCEL", "WARN", "USER_STOPPED", 0);
            case "SERVER_QUOTA_EXHAUSTED" ->
                    db.insertTaskEvent(taskId, "QUOTA", "WARN", "SERVER_QUOTA_EXCEEDED", 0);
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
            if (testFallback()) {
                log.warn("章节「{}」测试桩复核失败，跳过复核：{}", chapter, e.toString());
                db.insertTaskEvent(taskId, "REVIEW", "WARN",
                        "LLM_REVIEW_FAILED: " + abbreviate(e.getMessage()), 0);
                return List.of();
            }
            throw new com.examhelper.llm.LlmUnavailableException("复核模型不可用", e);
        }
    }

    private boolean testFallback() {
        return props.llm() != null && "true".equalsIgnoreCase(props.llm().mock());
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
            LlmClient.LlmResult result = llm.chat(ownerId, task.id(), "Writer", chapter, "pro",
                    prompt.system(), prompt.user(), true, props.write().maxOutputTokens());
            WriterOutput parsed = parseWriter(result.content());
            return new WriterOutput(sanitize(parsed.html()), parsed.memory(), parsed.citations(),
                    parsed.practices(), result.promptTokens(), result.completionTokens());
        }
        if (testFallback()) {
            return offline(chapter, chunks, docs, citations);
        }
        throw new com.examhelper.llm.LlmUnavailableException("LLM 不可用");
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
                    parsed.practices(), result.promptTokens(), result.completionTokens());
        } catch (Exception e) {
            if (testFallback()) {
                log.warn("章节「{}」测试桩重写失败，保留首版：{}", chapter, e.toString());
                warnings.add("章节「" + chapter + "」重写失败，保留首版内容");
                return null;
            }
            throw new com.examhelper.llm.LlmUnavailableException("重写模型不可用", e);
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
        List<WriterPractice> practices = new ArrayList<>();
        if (node.path("practices").isArray()) {
            for (JsonNode item : node.path("practices")) {
                practices.add(new WriterPractice(
                        item.path("stem").asText(""),
                        item.path("answer").asText(""),
                        item.path("analysis").asText(""),
                        com.examhelper.model.DomainEnums.PracticeSourceKind.valueOf(
                                item.path("sourceKind").asText("SELF")),
                        nullableValue(item, "bankCategory",
                                com.examhelper.model.DomainEnums.BankCategory::valueOf),
                        nullableValue(item, "processing",
                                com.examhelper.model.DomainEnums.PracticeProcessing::valueOf),
                        com.examhelper.model.DomainEnums.AnswerOrigin.valueOf(
                                item.path("answerOrigin").asText("MODEL_DERIVED")),
                        stringList(item.path("pSlots")), stringList(item.path("sSlots")),
                        item.path("identityText").asText("")));
            }
        }
        return new WriterOutput(html, memory, citations, practices, 0, 0);
    }

    private static <T> T nullableValue(JsonNode node, String field,
                                       java.util.function.Function<String, T> parser) {
        String value = node.path(field).asText("");
        if (value.isBlank() || "null".equalsIgnoreCase(value)) {
            return null;
        }
        return parser.apply(value);
    }

    private static List<String> stringList(JsonNode node) {
        List<String> values = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(value -> values.add(value.asText()));
        }
        return values;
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