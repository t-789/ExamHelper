package com.examhelper.agent;

import com.examhelper.agent.KnowledgeMap.Chapter;
import com.examhelper.billing.QuotaService;
import com.examhelper.billing.StopReasonArbiter;
import com.examhelper.config.ExamHelperProperties;
import com.examhelper.llm.LlmClient;
import com.examhelper.llm.ModelOutputException;

import com.examhelper.model.DomainEnums.PracticeMode;
import com.examhelper.model.DomainEnums.PracticeProcessing;
import com.examhelper.model.DomainEnums.PracticeSourceKind;
import com.examhelper.model.DomainEnums.StopReason;
import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.Course;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.PracticeRequirement;
import com.examhelper.model.Models.QuestionUnit;
import com.examhelper.model.Models.ReviewFindingRow;
import com.examhelper.model.Models.SectionRow;
import com.examhelper.model.Models.TaskRow;
import com.examhelper.model.Models.WriterPractice;
import com.examhelper.index.CourseIndexConsistencyService;
import com.examhelper.plan.PlanControls;
import com.examhelper.plan.PlanSpec;

import com.examhelper.plan.ScopeParser;
import com.examhelper.practice.ChapterNameMatcher;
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
import com.examhelper.write.MarkdownMathRenderer;
import com.examhelper.write.MemoryCompressor;
import com.examhelper.write.MemoryCompressor.SectionMemory;
import com.examhelper.write.PromptBuilder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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
    private static final Pattern H3_BLOCK = Pattern.compile(
            "(?is)(<h3\\b[^>]*>.*?</h3>)(.*?)(?=<h3\\b|$)");
    private static final Pattern TOPIC_CONTAINER = Pattern.compile(
            "(?is)class\\s*=\\s*(\"[^\"]*\\btopic\\b|'[^']*\\btopic\\b)");
    private static final Pattern TOPIC_OPEN = Pattern.compile(
            "(?is)<(article|div|section)\\b[^>]*\\bclass\\s*=\\s*"
                    + "(\"[^\"]*\\btopic\\b[^\"]*\"|'[^']*\\btopic\\b[^']*')[^>]*>");
    private static final Pattern TOPIC_BLOCK = Pattern.compile(
            "(?is)<(article|div|section)\\b[^>]*\\bclass\\s*=\\s*"
                    + "(\"[^\"]*\\btopic\\b[^\"]*\"|'[^']*\\btopic\\b[^']*')[^>]*>.*?</\\1>");
    private static final Pattern DATA_PRIORITY = Pattern.compile(
            "(?is)\\bdata-priority\\s*=\\s*(\"([^\"]*)\"|'([^']*)')");
    private static final java.util.Set<String> VALID_PRIORITIES =
            java.util.Set.of("必会", "常考", "了解", "查表定位");
    private static final Pattern BADGE_CLASS = Pattern.compile(
            "(?is)class\\s*=\\s*(\"badge\\s+(must|often|know|lookup)\""
                    + "|'badge\\s+(must|often|know|lookup)')");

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
    private final Set<String> executingTasks = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Map<String, java.util.concurrent.Future<?>> submittedTasks =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Set<Integer>> runningChapters =
            new java.util.concurrent.ConcurrentHashMap<>();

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
        return createTask(courseId, request, PlanControls.NONE);
    }

    public TaskRow createTask(String courseId, String request, PlanControls controls) {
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
        PlanDraft draft = buildDraft(course, request, controls);
        if (!draft.conflicts().isEmpty()) {
            throw new ApiException(400, "PLAN_CONFLICT", String.join("；", draft.conflicts()));
        }
        PlanSpec spec = draft.spec();
        quotaService.requireMin(db.getCourseOwner(courseId));
        if (!llm.available() && !testFallback()) {
            throw new ApiException(503, "LLM_UNAVAILABLE", "模型服务不可用");
        }
        TaskRow task = new TaskRow(Json.id(), courseId, request, "PENDING", null,
                db.baselineTokens(courseId), null, System.currentTimeMillis(), 0,
                null, spec.depth(), spec.needPractice(), Json.write(spec), 0, null);
        db.insertTask(task);
        db.setTaskPlan(task.id(), planJson(draft.plan(), List.of(), spec));
        try {
            submitExecution(task.id());
        } catch (java.util.concurrent.RejectedExecutionException e) {
            db.setTaskStatus(task.id(), "FAILED", "生成队列暂不可用，请稍后重试");
            throw new ApiException(503, "GENERATION_QUEUE_UNAVAILABLE", "生成队列暂不可用，请稍后重试");
        }
        return task;
    }

    private void submitExecution(String taskId) {
        executingTasks.add(taskId);
        java.util.concurrent.FutureTask<Void> future = new java.util.concurrent.FutureTask<>(() -> {
            try {
                run(taskId);
            } finally {
                executingTasks.remove(taskId);
            }
            return null;
        });
        submittedTasks.put(taskId, future);
        try {
            executor.execute(() -> {
                try {
                    future.run();
                } finally {
                    submittedTasks.remove(taskId, future);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            submittedTasks.remove(taskId, future);
            executingTasks.remove(taskId);
            throw e;
        }
    }

    /** 取消仍在队列中等待执行的任务，并释放 executingTasks 登记。 */
    public void cancelQueued(String taskId) {
        java.util.concurrent.Future<?> future = submittedTasks.remove(taskId);
        if (future != null && future.cancel(false)) {
            executingTasks.remove(taskId);
        }
    }

    public boolean isExecuting(String taskId) {
        return executingTasks.contains(taskId);
    }

    public List<Integer> runningChapterIndices(String taskId) {
        Set<Integer> indices = runningChapters.get(taskId);
        if (indices == null || indices.isEmpty()) {
            return List.of();
        }
        List<Integer> sorted = new ArrayList<>(indices);
        Collections.sort(sorted);
        return sorted;
    }

    private void markChapterRunning(String taskId, int idx) {
        runningChapters.computeIfAbsent(taskId,
                k -> java.util.concurrent.ConcurrentHashMap.newKeySet()).add(idx);
    }

    private void unmarkChapterRunning(String taskId, int idx) {
        Set<Integer> indices = runningChapters.get(taskId);
        if (indices != null) {
            indices.remove(idx);
        }
    }

    /** 使用原确认计划续跑，不重新规划，不重算或删除已提交章节。 */
    public TaskRow retryTask(String taskId) {
        synchronized (db) {
            TaskRow task = db.getTask(taskId);
            if (task == null) throw ApiException.notFound("任务不存在");
            if (executingTasks.contains(taskId) || "PENDING".equals(task.status())
                    || "RUNNING".equals(task.status())) {
                return task; // 重复点击/请求重发不创建第二个执行体
            }
            if (!Set.of("FAILED", "PARTIAL").contains(task.status())) {
                throw ApiException.conflict("TASK_NOT_RETRYABLE", "已完成任务无需重试");
            }
            String json = db.getTaskPlan(taskId);
            if (json == null || json.isBlank()) {
                throw ApiException.conflict("TASK_PLAN_UNAVAILABLE", "原任务缺少生成计划，请新建任务");
            }
            Plan plan;
            try {
                plan = parsePlan(json);
                if (plan.chapters().isEmpty()) throw new IllegalArgumentException();
            } catch (Exception e) {
                throw ApiException.conflict("TASK_PLAN_UNAVAILABLE", "原任务计划无效，请新建任务");
            }
            if (consistencyService != null) consistencyService.requireCanGenerate(task.courseId());
            var indexJob = db.currentIndexJob(task.courseId());
            if (indexJob == null || !"DONE".equals(indexJob.status())) {
                throw ApiException.conflict("INDEX_REBUILD_REQUIRED", "请先完成课程索引后再继续生成");
            }
            List<SectionRow> saved = db.listSections(taskId);
            Set<Integer> savedIndices = new HashSet<>();
            for (SectionRow section : saved) {
                if (section.idx() < 0 || section.idx() >= plan.chapters().size()
                        || !savedIndices.add(section.idx())
                        || !section.chapter().equals(plan.chapters().get(section.idx()).chapter())) {
                    throw ApiException.conflict("TASK_PLAN_UNAVAILABLE", "已保存章节与原计划不一致，请新建任务");
                }
            }
            boolean remaining = saved.size() < plan.chapters().size();
            for (PlanChapter chapter : plan.chapters()) {
                if (chapter.chunkIds().isEmpty()) {
                    throw ApiException.conflict("TASK_MATERIALS_CHANGED", "原任务资料不可用，请新建任务");
                }
                for (String chunkId : chapter.chunkIds()) {
                    ChunkRow chunk = db.getChunk(chunkId);
                    DocumentRow doc = chunk == null ? null : db.getDocument(chunk.documentId());
                    if (chunk == null || !task.courseId().equals(chunk.courseId())
                            || doc == null || !"OK".equals(doc.status())
                            || (doc.role() != null && !doc.role().isBlank()
                                && !"LECTURE".equals(doc.role()))) {
                        throw ApiException.conflict("TASK_MATERIALS_CHANGED",
                                "原任务引用的资料已变化，请新建任务");
                    }
                }
            }
            if (remaining) {
                quotaService.requireMin(db.getCourseOwner(task.courseId()));
                if (!llm.available() && !testFallback()) {
                    throw new ApiException(503, "LLM_UNAVAILABLE", "模型服务不可用");
                }
            }
            if (!db.resumeTask(taskId)) {
                throw ApiException.conflict("TASK_NOT_RETRYABLE", "任务状态已变化，请刷新后重试");
            }
            try {
                submitExecution(taskId);
            } catch (java.util.concurrent.RejectedExecutionException e) {
                db.setTaskStatus(taskId, "FAILED", "生成队列暂不可用，请稍后继续生成");
                db.setTaskErrorCode(taskId, "GENERATION_QUEUE_UNAVAILABLE");
                throw new ApiException(503, "GENERATION_QUEUE_UNAVAILABLE", "生成队列暂不可用");
            }
            db.insertTaskEvent(taskId, "RETRY", "OK", "TASK_RESUMED", 0);
            return db.getTask(taskId);
        }
    }

    public static final int MAX_PRACTICE_TOTAL = 20;
    public static final int MAX_SELF_PRACTICE_TOTAL = 5;

    public record PracticeBounds(int bankCount, int max, int suggested, boolean selfMode,
                                 String hint) {
    }

    public int availableBankQuestionCount(String courseId) {
        return practiceGeneration == null ? 0
                : practiceGeneration.availableBankQuestionCount(courseId);
    }

    public static PracticeBounds practiceBounds(String courseType, int selectedChapters,
                                                int bankCount) {
        int safeChapters = Math.max(0, selectedChapters);
        int safeBank = Math.max(0, bankCount);
        if ("LOOKUP".equals(courseType)) {
            return new PracticeBounds(safeBank, 0, 0, false,
                    "开卷查阅课以出处索引和概念定位为主，不配练习题");
        }
        if (safeBank > 0) {
            int max = Math.min(MAX_PRACTICE_TOTAL, safeBank);
            int suggested = safeChapters > 0
                    ? Math.min(max, Math.max(1, safeChapters * 2)) : 0;
            String hint = safeBank > MAX_PRACTICE_TOTAL
                    ? "已识别 " + safeBank + " 道去重题库题，单次最多生成 " + max
                            + " 道（建议 " + suggested + " 道）"
                    : "已识别 " + safeBank + " 道去重题库题，最多可生成 " + max
                            + " 道（建议 " + suggested + " 道）";
            return new PracticeBounds(safeBank, max, suggested, false, hint);
        }
        int max = safeChapters > 0 ? MAX_SELF_PRACTICE_TOTAL : 0;
        int suggested = safeChapters > 0 ? Math.min(max, safeChapters * 2) : 0;
        String hint = safeChapters > 0
                ? "未检测到题库题目，将依据讲义自编；最多 " + max + " 道（建议 " + suggested + " 道）"
                : "未检测到题库题目，请先选择章节";
        return new PracticeBounds(0, max, suggested, true, hint);
    }

    private static long requestedPracticeTotal(PlanSpec spec, int selectedChapters) {
        if (spec == null || !spec.needPractice() || spec.formulaOnly()) {
            return 0L;
        }
        if (spec.practicePerChapter() > 0) {
            try {
                return Math.multiplyExact((long) spec.practicePerChapter(),
                        Math.max(1, selectedChapters));
            } catch (ArithmeticException e) {
                return Long.MAX_VALUE;
            }
        }
        long count = switch (spec.practiceMode()) {
            case EXACT -> spec.practiceTarget() == null ? 0L : spec.practiceTarget();
            case AT_LEAST -> spec.practiceMinimum() == null ? 0L : spec.practiceMinimum();
            case AT_MOST -> spec.practiceMaximum() == null ? 0L : spec.practiceMaximum();
            case NONE -> 0L;
        };
        if (spec.practicePerChapterScope() && count > 0) {
            try {
                return Math.multiplyExact(count, Math.max(1, selectedChapters));
            } catch (ArithmeticException e) {
                return Long.MAX_VALUE;
            }
        }
        return Math.max(0L, count);
    }

    /** 生成页计划预览与任务创建共用同一份计划，预览不落库、不扣额度、不调用模型。 */
    public Map<String, Object> previewPlan(String courseId, String request, PlanControls controls) {
        Course course = db.getCourse(courseId);
        if (course == null) {
            throw new IllegalArgumentException("课程不存在");
        }
        PlanDraft draft = buildDraft(course, request, controls);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("depth", draft.spec().depth());
        resp.put("language", draft.spec().language());
        resp.put("allChapters", draft.spec().allChapters());
        resp.put("practiceTotal", draft.plan().chapters().stream()
                .mapToInt(PlanChapter::practiceCount).sum());
        Map<String, Object> limit = new LinkedHashMap<>();
        limit.put("bankCount", draft.bounds().bankCount());
        limit.put("max", draft.bounds().max());
        limit.put("suggested", draft.bounds().suggested());
        limit.put("selfMode", draft.bounds().selfMode());
        limit.put("hint", draft.bounds().hint());
        resp.put("practiceLimit", limit);
        resp.put("chapters", draft.plan().chapters().stream().map(chapter -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("chapter", chapter.chapter());
            item.put("chunkCount", chapter.chunkIds().size());
            item.put("estTokens", chapter.estTokens());
            item.put("depth", chapter.depth());
            item.put("practiceCount", chapter.practiceCount());
            return item;
        }).toList());
        resp.put("missing", draft.missing());
        resp.put("conflicts", draft.conflicts());
        return resp;
    }

    /** 生成页章节目录：与执行目录一致，只含教学资料（不含试卷/作业）。 */
    public List<Map<String, Object>> reviewChapters(String courseId) {
        Course course = db.getCourse(courseId);
        if (course == null) {
            throw new IllegalArgumentException("课程不存在");
        }
        List<Chapter> chapters = KnowledgeMap.buildReview(db.listDocuments(courseId),
                db.listChunks(courseId));
        List<Map<String, Object>> result = new ArrayList<>();
        for (Chapter chapter : chapters) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", chapter.name());
            item.put("documents", chapter.documents().size());
            item.put("chunks", chapter.chunks().size());
            item.put("estTokens", chapter.estTokens());
            item.put("files", chapter.documents().stream().map(DocumentRow::relPath).toList());
            item.put("chapterNumber", KnowledgeMap.chapterNumber(chapter.name()));
            result.add(item);
        }
        return result;
    }

    private record PlanDraft(Course course, PlanSpec spec, List<Chapter> chapters, Plan plan,
                             List<Map<String, Object>> missing, List<String> conflicts,
                             PracticeBounds bounds) {
    }

    private PlanDraft buildDraft(Course course, String request, PlanControls controls) {
        List<DocumentRow> docs = db.listDocuments(course.id());
        List<ChunkRow> chunks = db.listChunks(course.id());
        List<Chapter> chapters = KnowledgeMap.buildReview(docs, chunks);
        if (chapters.isEmpty()) {
            throw new IllegalArgumentException("课程还没有可用文本，请先导入资料（支持 pdf/ppt/pptx/doc/docx）");
        }
        PlanSpec base = ScopeParser.parse(request, chapters.size(), props.plan().defaultDepth());
        List<Chapter> scoped = selectChapters(chapters, controls, base);
        Set<Integer> scopedNumbers = scoped.stream()
                .map(chapter -> KnowledgeMap.chapterNumber(chapter.name()))
                .filter(number -> number > 0)
                .collect(Collectors.toCollection(java.util.LinkedHashSet::new));
        boolean allSelected = scoped.size() == chapters.size();
        PlanSpec spec = mergeSpec(base, controls, scopedNumbers, allSelected);
        if ("LOOKUP".equals(course.type()) && spec.needPractice()) {
            throw new ApiException(400, "LOOKUP_NO_PRACTICE",
                    "开卷查阅课不配练习题；请将题量设为 0，或改选其他课程类型");
        }
        PracticeBounds bounds = practiceBounds(course.type(), scoped.size(),
                availableBankQuestionCount(course.id()));
        long requestedPractice = requestedPracticeTotal(spec, scoped.size());
        if (requestedPractice > bounds.max()) {
            String message = bounds.bankCount() > 0
                    ? "题量超出上限：当前已识别 " + bounds.bankCount() + " 道题库题，本次最多可生成 "
                            + bounds.max() + " 道（建议 " + bounds.suggested() + " 道）"
                    : "题量超出上限：当前未检测到题库题目，依讲义自编最多可生成 "
                            + bounds.max() + " 道（建议 " + bounds.suggested() + " 道）";
            throw new ApiException(400, "PRACTICE_LIMIT_EXCEEDED", message);
        }
        List<String> conflicts = planConflicts(base, controls, scoped, chapters);
        Plan plan = plan(course, scoped, request, spec);
        return new PlanDraft(course, spec, scoped, plan, missingMaterials(docs), conflicts, bounds);
    }

    private static List<Chapter> selectChapters(List<Chapter> chapters, PlanControls controls,
                                                PlanSpec base) {
        if (controls == null || !controls.chaptersExplicit()) {
            List<Chapter> scoped = new ArrayList<>();
            for (Chapter chapter : chapters) {
                int number = KnowledgeMap.chapterNumber(chapter.name());
                if (base.allChapters() || (number > 0 && base.includes(number))) {
                    scoped.add(chapter);
                }
            }
            if (scoped.isEmpty()) {
                throw new ApiException(400, "RANGE_NOT_MATCHED", rangeMessage(chapters));
            }
            return scoped;
        }
        if (controls.emptyChapterSelection()) {
            throw new ApiException(400, "EMPTY_CHAPTER_SELECTION", "请至少选择一个章节");
        }
        if (controls.hasChapterSelection()) {
            Set<String> names = new java.util.LinkedHashSet<>(controls.chapterNames());
            Set<String> available = chapters.stream().map(Chapter::name).collect(Collectors.toSet());
            List<String> unknown = names.stream().filter(name -> !available.contains(name)).toList();
            if (!unknown.isEmpty()) {
                throw new ApiException(400, "RANGE_NOT_MATCHED",
                        "未找到所选章节：" + String.join("、", unknown) + "；请刷新章节列表后重试");
            }
            return chapters.stream().filter(chapter -> names.contains(chapter.name())).toList();
        }
        Set<Integer> numbers = new java.util.LinkedHashSet<>(controls.chapterIndexes());
        Set<Integer> available = chapters.stream()
                .map(chapter -> KnowledgeMap.chapterNumber(chapter.name()))
                .filter(number -> number > 0).collect(Collectors.toSet());
        List<Integer> unknown = numbers.stream().filter(number -> !available.contains(number)).toList();
        if (!unknown.isEmpty()) {
            throw new ApiException(400, "RANGE_NOT_MATCHED",
                    "未找到所选章节：" + unknown + "；请刷新章节列表后重试");
        }
        return chapters.stream()
                .filter(chapter -> numbers.contains(KnowledgeMap.chapterNumber(chapter.name())))
                .toList();
    }

    /** 补充说明与控件冲突时只提示，由用户在提交前修正；执行不会静默覆盖控件。 */
    private static List<String> planConflicts(PlanSpec base, PlanControls controls,
                                              List<Chapter> scoped, List<Chapter> all) {
        List<String> conflicts = new ArrayList<>();
        if (controls == null || !controls.chaptersExplicit()) {
            return conflicts;
        }
        Set<Integer> requested = base.chapterIndexes();
        if (requested != null && !requested.isEmpty()) {
            if (scoped.size() == all.size()) {
                conflicts.add("补充说明指定了范围，但章节控件选择了全部章节；请调整控件或修改补充说明");
            } else {
                Set<Integer> selected = scoped.stream()
                        .map(chapter -> KnowledgeMap.chapterNumber(chapter.name()))
                        .filter(number -> number > 0).collect(Collectors.toSet());
                if (!selected.isEmpty() && !selected.equals(requested)) {
                    conflicts.add("补充说明中的章节范围与控件选择不一致；请修改补充说明或重新选择章节");
                }
            }
        }
        if (controls.practiceTotal() != null && base.practiceTarget() != null
                && base.practiceMode() == PracticeMode.EXACT
                && controls.practiceTotal().longValue() != base.practiceTarget()) {
            conflicts.add("补充说明中的题量（" + base.practiceTarget() + "）与控件题量（"
                    + controls.practiceTotal() + "）不一致；请修改其中一处");
        }
        return conflicts;
    }

    /** 兼容旧调用：没有章节名时按已给出的章号合并。 */
    static PlanSpec mergeSpec(PlanSpec base, PlanControls controls) {
        Set<Integer> numbers;
        if (controls == null || !controls.chaptersExplicit()) {
            numbers = base.chapterIndexes();
        } else {
            numbers = controls.chapterIndexes() == null ? Set.of() : Set.copyOf(controls.chapterIndexes());
        }
        return mergeSpec(base, controls, numbers, false);
    }

    static PlanSpec mergeSpec(PlanSpec base, PlanControls controls, Set<Integer> selectedNumbers,
                              boolean allSelected) {
        if (controls == null || controls.isEmpty()) {
            return base;
        }
        Set<Integer> chapters = controls.chaptersExplicit()
                ? (allSelected ? Set.of()
                : Set.copyOf(selectedNumbers == null ? Set.of() : selectedNumbers))
                : base.chapterIndexes();
        boolean depthProvided = controls.depth() != null && !controls.depth().isBlank();
        String depth = depthProvided ? controls.depth().strip() : base.depth();
        if (!"brief".equals(depth) && !"standard".equals(depth) && !"deep".equals(depth)) {
            throw new ApiException(400, "INVALID_DEPTH", "深度只能是 brief、standard 或 deep");
        }
        // 统一深度与逐章 detail 互斥：控件给出深度后，旧的自然语言 detail 不得覆盖它
        Set<Integer> detail = depthProvided ? Set.of() : base.detailIndexes();
        String language = controls.language() != null && !controls.language().isBlank()
                ? PlanSpec.normalizeLanguage(controls.language()) : base.language();
        if (controls.practiceTotal() == null) {
            return new PlanSpec(chapters, detail, depth, base.practiceTotal(),
                    base.practicePerChapter(), base.formulaOnly(), base.raw(), base.practiceMode(),
                    base.practiceTarget(), base.practiceMinimum(), base.practiceMaximum(),
                    base.practicePerChapterScope(), language);
        }
        int total = controls.practiceTotal();
        if (total < 0) {
            throw new ApiException(400, "INVALID_PRACTICE_COUNT", "题量不能为负数");
        }
        if (total == 0) {
            return new PlanSpec(chapters, detail, depth, 0, 0, base.formulaOnly(), base.raw(),
                    PracticeMode.NONE, null, 0L, null, false, language);
        }
        // 明确题量优先于自然语言中的「只看公式」
        return new PlanSpec(chapters, detail, depth, total, 0, false, base.raw(),
                PracticeMode.EXACT, (long) total, (long) total, null, false, language);
    }

    private static String rangeMessage(List<Chapter> chapters) {
        String available = chapters.stream().limit(8).map(Chapter::name)
                .collect(Collectors.joining("、"));
        return "未找到所选章节的可用资料。当前可选章节：" + available
                + (chapters.size() > 8 ? " 等" : "") + "；请调整章节选择后重试。";
    }

    private static List<Map<String, Object>> missingMaterials(List<DocumentRow> docs) {
        List<Map<String, Object>> missing = new ArrayList<>();
        for (DocumentRow doc : docs) {
            String status = doc.status();
            if (status == null || "OK".equals(status) || "SKIPPED".equals(status)) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("relPath", doc.relPath());
            item.put("status", status);
            item.put("reason", switch (status) {
                case "LOW_TEXT" -> "可用文本过少";
                case "ERROR" -> "解析失败";
                default -> status;
            });
            missing.add(item);
        }
        return missing;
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
            Retriever.Result picked = Retriever.selectWithSectionCoverage(chapter.chunks(), keywords,
                    budget, maxChunks);
            Map<String, String> citations = CitationMap.of(picked.chunks()).asMap();
            result.add(new PlanChapter(chapter.name(), picked.chunkIds(), picked.estTokens(),
                    citations, depth, practiceByChapter.getOrDefault(chapter.name(), 0)));
        }
        return new Plan(llm.available() ? "llm" : "offline", result);
    }

    private int budgetFor(Course course, String depth) {
        return budgetFor(course == null ? "HARD" : course.type(), depth,
                props.plan().defaultBudget());
    }

    static int budgetFor(String courseType, String depth, int defaultBudget) {
        int base = Math.max(2000, defaultBudget);
        int courseBudget = switch (courseType == null ? "HARD" : courseType) {
            case "PASS" -> (int) Math.round(base * 0.85);
            case "LOOKUP" -> base;
            default -> base;
        };
        if ("deep".equals(depth)) {
            return (int) Math.round(courseBudget * 1.8);
        }
        if ("brief".equals(depth)) {
            return Math.max(2500, (int) Math.round(courseBudget * 0.55));
        }
        return courseBudget;
    }

    /** 有详细范围时全部章节仍生成：detail 章 deep，其余 standard；无 detail 沿用整体深度。 */
    static String chapterDepth(PlanSpec spec, String chapterName) {
        if (spec.detailIndexes() == null || spec.detailIndexes().isEmpty()) {
            return spec.depth();
        }
        int number = KnowledgeMap.chapterNumber(chapterName);
        return spec.detailIndexes().contains(number) ? "deep" : "standard";
    }

    /** 题量分配：每章固定题量优先；有 detail 优先分配，否则余数按均匀步长跨章分布。 */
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
        if (spec.detailIndexes() != null && !spec.detailIndexes().isEmpty()) {
            List<Chapter> order = new ArrayList<>(chapters);
            order.sort(java.util.Comparator.comparingInt(chapter -> {
                int number = KnowledgeMap.chapterNumber(chapter.name());
                return spec.detailIndexes().contains(number) ? 0 : 1;
            }));
            for (int i = 0; i < order.size(); i++) {
                int count = base + (i < remainder ? 1 : 0);
                if (count > 0) {
                    result.put(order.get(i).name(), count);
                }
            }
            return result;
        }
        Set<Integer> extra = new HashSet<>();
        for (int i = 0; i < remainder; i++) {
            int idx = (int) ((long) i * chapters.size() / remainder);
            extra.add(idx);
        }
        for (int i = 0; i < chapters.size(); i++) {
            int count = base + (extra.contains(i) ? 1 : 0);
            if (count > 0) {
                result.put(chapters.get(i).name(), count);
            }
        }
        return result;
    }

    /** 每章块数上限随深度自适应：brief=ceil(0.5×) 下限 4（不超过基准），standard=基准，deep=2×基准。 */
    static int maxChunksForDepth(int base, String depth) {
        int safeBase = Math.max(1, base);
        if ("deep".equals(depth)) {
            return Math.max(safeBase + 1, safeBase * 2);
        }
        if ("brief".equals(depth)) {
            return Math.min(safeBase, Math.max(4, (int) Math.ceil(safeBase * 0.5)));
        }
        return safeBase;
    }

    private String planJson(Plan plan, List<String> warnings, PlanSpec spec) {
        return planJson(plan, warnings, spec, "");
    }

    private String planJson(Plan plan, List<String> warnings, PlanSpec spec,
                            String globalSkeleton) {
        ObjectNode root = Json.MAPPER.createObjectNode();
        root.put("mode", plan.mode());
        root.put("depth", spec == null ? "standard" : spec.depth());
        root.put("language", spec == null ? "zh" : spec.language());
        root.put("needPractice", spec != null && spec.needPractice());
        if (globalSkeleton != null && !globalSkeleton.isBlank()) {
            root.put("globalSkeleton", globalSkeleton);
        }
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

    /** 执行阶段只消费任务创建时确认的计划，不再重新解释原始请求。 */
    private static PlanSpec parseSpec(TaskRow task, Plan plan) {
        String json = task.scopeJson();
        if (json != null && !json.isBlank()) {
            try {
                JsonNode root = Json.MAPPER.readTree(json);
                String depth = root.path("depth").asText(
                        task.depth() == null ? "standard" : task.depth());
                PracticeMode mode = PracticeMode.valueOf(root.path("practiceMode").asText("NONE"));
                Long minimum = root.path("practiceMinimum").isMissingNode()
                        || root.path("practiceMinimum").isNull()
                        ? 0L : root.path("practiceMinimum").asLong(0L);
                return new PlanSpec(intSet(root.path("chapterIndexes")),
                        intSet(root.path("detailIndexes")), depth,
                        root.path("practiceTotal").asInt(0),
                        root.path("practicePerChapter").asInt(0),
                        root.path("formulaOnly").asBoolean(false),
                        root.path("raw").asText(task.request()), mode,
                        nullableLong(root.path("practiceTarget")), minimum,
                        nullableLong(root.path("practiceMaximum")),
                        root.path("practicePerChapterScope").asBoolean(false),
                        root.path("language").asText("zh"));
            } catch (Exception ignored) {
                // 历史任务的 scope_json 不可读时退回自然语言解析
            }
        }
        return ScopeParser.parse(task.request(), plan.chapters().size(),
                task.depth() == null ? "standard" : task.depth());
    }

    private static Set<Integer> intSet(JsonNode node) {
        Set<Integer> values = new java.util.LinkedHashSet<>();
        if (node != null && node.isArray()) {
            node.forEach(item -> {
                int value = item.asInt(0);
                if (value > 0) {
                    values.add(value);
                }
            });
        }
        return values;
    }

    private static Long nullableLong(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        return node.asLong();
    }

    /** Writer 只看到确认后的范围与题量，原始自然语言降为补充偏好。 */
    static String effectiveRequest(PlanSpec spec, List<String> chapterNames, String raw) {
        if (spec == null) {
            return raw == null ? "" : raw.strip();
        }
        List<String> names = chapterNames == null ? List.of() : chapterNames;
        if (spec.isEnglish()) {
            StringBuilder text = new StringBuilder();
            if (names.size() > 1) {
                text.append("This study guide covers ").append(names.size())
                        .append(" chapters (written chapter-by-chapter; write ONLY the chapter assigned in this call): ")
                        .append(String.join(", ", names)).append(".\n");
            } else if (names.size() == 1) {
                text.append("Generate only this chapter: ").append(names.get(0)).append(".\n");
            }
            text.append("Depth: ").append(switch (spec.depth()) {
                case "brief" -> "Brief";
                case "deep" -> "Deep";
                default -> "Standard";
            }).append(".\n");
            if (spec.formulaOnly()) {
                text.append("Focus on formulas/core definitions only.\n");
            } else if (spec.practiceMode() == PracticeMode.EXACT
                    && spec.practicePerChapter() > 0) {
                text.append("Practice items per chapter: ").append(spec.practicePerChapter()).append(".\n");
            } else if (spec.practiceMode() == PracticeMode.EXACT && spec.practiceTarget() != null) {
                text.append("Total practice items across selected chapters: ")
                        .append(spec.practiceTarget()).append(".\n");
            } else {
                text.append("No practice items requested.\n");
            }
            if (raw != null && !raw.isBlank()) {
                text.append("Additional user preferences (do not override scope or item count): ")
                        .append(raw.strip());
            }
            return text.toString().strip();
        }
        StringBuilder text = new StringBuilder();
        if (names.size() > 1) {
            text.append("整份复习指南共涵盖以下 ").append(names.size())
                    .append(" 章（系统分章独立编写，本次调用仅编写当前指定章）：")
                    .append(String.join("、", names)).append("。\n");
        } else if (names.size() == 1) {
            text.append("本次只生成以下章节：").append(names.get(0)).append("。\n");
        }
        text.append("内容深度：").append(switch (spec.depth()) {
            case "brief" -> "速览";
            case "deep" -> "详解";
            default -> "标准";
        }).append("。\n");
        if (spec.formulaOnly()) {
            text.append("本次只整理公式。\n");
        } else if (spec.practiceMode() == PracticeMode.EXACT
                && spec.practicePerChapter() > 0) {
            text.append("每章练习题：").append(spec.practicePerChapter()).append(" 道。\n");
        } else if (spec.practiceMode() == PracticeMode.EXACT && spec.practiceTarget() != null) {
            text.append("练习题总题量：").append(spec.practiceTarget()).append(" 道。\n");
        } else {
            text.append("本次不配练习题。\n");
        }
        if (raw != null && !raw.isBlank()) {
            text.append("内容偏好（不得改变上述范围与题量）：").append(raw.strip());
        }
        return text.toString().strip();
    }

    // ---------------- 执行 ----------------

    private void run(String taskId) {
        TaskRow task = db.getTask(taskId);
        if (task == null || !db.startPendingTask(taskId)) {
            return;
        }
        try {
            Course course = db.getCourse(task.courseId());
            String ownerId = db.getCourseOwner(task.courseId());
            Plan plan = parsePlan(db.getTaskPlan(taskId));
            PlanSpec spec = parseSpec(task, plan);
            String executeRequest = effectiveRequest(spec,
                    plan.chapters().stream().map(PlanChapter::chapter).toList(), task.request());
            boolean practiceAllowed = !"LOOKUP".equals(course.type()) && !spec.formulaOnly();
            Map<String, DocumentRow> docs = new HashMap<>();
            List<DocumentRow> allDocs = db.listDocuments(task.courseId());
            allDocs.forEach(d -> docs.put(d.id(), d));
            List<ChunkRow> allChunks = db.listChunks(task.courseId());
            List<Chapter> reviewChapters = KnowledgeMap.buildReview(allDocs, allChunks);
            Map<String, List<ChunkRow>> chapterAllChunks = new LinkedHashMap<>();
            for (Chapter ch : reviewChapters) {
                chapterAllChunks.put(ch.name(), ch.chunks());
            }
            Map<String, List<String>> kpByChunk = db.chunkKnowledgePointsByCourse(task.courseId());
            Map<String, List<String>> chapterKeywords =
                    PracticeGenerationService.buildChapterKeywords(reviewChapters, kpByChunk);

            List<SectionMemory> memories = new ArrayList<>();
            List<String> warnings = Collections.synchronizedList(new ArrayList<>());
            AtomicInteger llmSections = new AtomicInteger();
            AtomicInteger rewriteCounter = new AtomicInteger(db.getTaskRewriteCount(taskId));
            int maxRewrite = props.review() == null ? 0 : Math.max(0, props.review().maxRewrite());
            boolean partial = false;
            String stopReason = null;
            Map<Integer, SectionRow> saved = db.listSections(taskId).stream()
                    .collect(Collectors.toMap(SectionRow::idx, s -> s));

            List<Integer> pendingIndices = new ArrayList<>();
            for (int i = 0; i < plan.chapters().size(); i++) {
                SectionRow previous = saved.get(i);
                if (previous != null) {
                    // 重建跨章记忆，只读已提交内容；已交付题目与槽位映射继续使用原任务数据。
                    SectionMemory restored;
                    try {
                        restored = Json.read(previous.memory(), SectionMemory.class);
                        if (restored == null || restored.concepts() == null || restored.formulas() == null
                                || restored.traps() == null || restored.carryForward() == null) {
                            throw new IllegalArgumentException("旧摘要结构不完整");
                        }
                    } catch (Exception e) {
                        restored = MemoryCompressor.compress(previous.chapter(), previous.html(),
                                previous.memory(), citedSlots(previous.html()));
                    }
                    memories.add(restored);
                    if (previous.inputTokens() > 0) llmSections.incrementAndGet();
                    continue;
                }
                PlanChapter cp = plan.chapters().get(i);
                if (!resolveChunks(cp.chunkIds()).isEmpty()) {
                    pendingIndices.add(i);
                }
            }

            // 按章序预分配题库家族，防止并发生成时多章抽中同一道题
            Set<String> reservedFamilies = new HashSet<>(practiceRepository.usedFamilies(taskId));
            Map<Integer, PracticeGenerationService.Pack> packsByIndex = new LinkedHashMap<>();
            for (int idx : pendingIndices) {
                PlanChapter cp = plan.chapters().get(idx);
                PracticeRequirement requirement = practiceAllowed && cp.practiceCount() > 0
                        ? spec.requirementFor(cp.practiceCount())
                        : PracticeRequirement.none();
                PracticeGenerationService.Pack pack = practiceGeneration.pack(task.courseId(),
                        cp.chapter(), requirement, taskId, reservedFamilies,
                        chapterKeywords.getOrDefault(cp.chapter(), List.of()));
                packsByIndex.put(idx, pack);
                for (PromptBuilder.PracticeMaterial material : pack.materials()) {
                    if (material.familyId() != null && !material.familyId().isBlank()) {
                        reservedFamilies.add(material.familyId());
                    }
                }
            }

            String globalSkeleton = buildGlobalSkeleton(plan.chapters(), chapterAllChunks, kpByChunk,
                    spec.isEnglish());
            if (!globalSkeleton.isBlank()) {
                db.setTaskPlan(taskId, planJson(plan, List.of(), spec, globalSkeleton));
            }
            int chapterConcurrency = props.write() == null
                    ? 1 : Math.max(1, props.write().chapterConcurrency());
            long cacheWarmupMs = props.write() == null
                    ? 0L : Math.max(0L, props.write().cacheWarmupMs());
            boolean asyncReview = props.review() != null && props.review().async()
                    && severeRules().isEmpty();
            boolean useAsyncReview = asyncReview && reviewLlmEnabled() && !pendingIndices.isEmpty();

            ExecutorService reviewPool = useAsyncReview
                    ? Executors.newFixedThreadPool(Math.min(4, Math.max(1, pendingIndices.size())),
                            r -> {
                                Thread t = new Thread(r, "examhelper-review");
                                t.setDaemon(true);
                                return t;
                            })
                    : null;
            List<CompletableFuture<Void>> reviewFutures = Collections.synchronizedList(new ArrayList<>());
            AtomicReference<Throwable> reviewError = new AtomicReference<>();
            AtomicReference<Throwable> chapterError = new AtomicReference<>();
            AtomicReference<String> stopReasonRef = new AtomicReference<>();
            Object commitLock = new Object();

            try {
                if (chapterConcurrency <= 1 || pendingIndices.size() <= 1) {
                    for (int i : pendingIndices) {
                        String candidate = taskStopCandidate(taskId, ownerId);
                        if (candidate != null) {
                            stopReasonRef.compareAndSet(null, candidate);
                            break;
                        }
                        PlanChapter cp = plan.chapters().get(i);
                        List<ChunkRow> chunks = resolveChunks(cp.chunkIds());
                        if (chunks.isEmpty()) {
                            continue;
                        }
                        markChapterRunning(taskId, i);
                        try {
                            PracticeRequirement requirement = practiceAllowed && cp.practiceCount() > 0
                                    ? spec.requirementFor(cp.practiceCount())
                                    : PracticeRequirement.none();
                            PracticeGenerationService.Pack pack = packsByIndex.get(i);
                            CitationMap citations = CitationMap.ofMap(cp.citations());
                            String crossMemory = MemoryCompressor.render(memories, 1600, spec.isEnglish());
                            String chapterOutline = buildChapterOutline(
                                    chapterAllChunks.getOrDefault(cp.chapter(), List.of()),
                                    cp.chunkIds(), docs, kpByChunk, spec.isEnglish());
                            PromptBuilder.Prompt prompt = promptBuilder.build(course, executeRequest,
                                    cp.chapter(), cp.depth() == null ? "standard" : cp.depth(),
                                    requirement, false, chunks, docs, citations, crossMemory,
                                    "LOOKUP".equals(course.type()), pack.materials(), chapterOutline,
                                    globalSkeleton, spec.language());

                            WriterOutput out = write(ownerId, task, cp.chapter(), prompt, chunks, docs,
                                    citations, warnings, spec.language());
                            if (out == null) {
                                stopReasonRef.compareAndSet(null, taskStopCandidate(taskId, ownerId));
                                break;
                            }
                            out = supplementPracticesIfShort(ownerId, task, cp, requirement, pack,
                                    prompt, out, spec.language());
                            if (out.inputTokens() > 0) {
                                llmSections.incrementAndGet();
                            }

                            List<ReviewFinding> firstFindings = new ArrayList<>(ReviewRules.check(
                                    cp.chapter(), out.html(), cp.citations(),
                                    db::getChunk, db::getDocument, spec.language()));
                            firstFindings.addAll(practiceReviewRules.check(cp.chapter(), requirement,
                                    out.practices(), pack.unitsBySlot(), false, spec.language()));
                            if (!asyncReview) {
                                firstFindings.addAll(llmReview(ownerId, taskId, cp.chapter(),
                                        out.html(), cp.citations(), spec.language()));
                            }
                            List<ReviewFindingRow> firstRows = persistFindings(taskId, cp.chapter(),
                                    firstFindings);

                            boolean rewritten = false;
                            if (hasFatal(firstFindings) && tryClaimRewrite(rewriteCounter, maxRewrite)) {
                                db.setTaskRewriteCount(taskId, rewriteCounter.get());
                                WriterOutput rewrittenOut = rewrite(ownerId, task, cp.chapter(),
                                        prompt, firstFindings, warnings, spec.language());
                                if (rewrittenOut != null) {
                                    out = supplementPracticesIfShort(ownerId, task, cp, requirement,
                                            pack, prompt, rewrittenOut, spec.language());
                                    rewritten = true;
                                    List<ReviewFinding> after = new ArrayList<>(ReviewRules.check(
                                            cp.chapter(), out.html(), cp.citations(),
                                            db::getChunk, db::getDocument, spec.language()));
                                    after.addAll(practiceReviewRules.check(cp.chapter(), requirement,
                                            out.practices(), pack.unitsBySlot(), false, spec.language()));
                                    resolveDisappeared(firstRows, after);
                                    persistNew(taskId, cp.chapter(), after, firstRows);
                                    long remaining = after.stream().filter(ReviewFinding::fatal).count();
                                    warnings.add("章节「" + cp.chapter() + "」存在致命质检问题，已自动重写"
                                            + "（任务累计 " + rewriteCounter.get() + "/" + maxRewrite + " 次）"
                                            + (remaining > 0 ? "，仍有 " + remaining + " 项未解决" : "，已修复"));
                                    db.insertTaskEvent(taskId, "REVIEW", "OK", "REWRITTEN", 0);
                                }
                            } else if (hasFatal(firstFindings)) {
                                warnings.add("章节「" + cp.chapter() + "」存在致命质检问题，但任务重写上限（"
                                        + maxRewrite + " 次）已用尽或未开启，仅保留质检标记");
                                db.insertTaskEvent(taskId, "REVIEW", "WARN", "REWRITE_LIMIT_REACHED", 0);
                            }

                            SectionMemory memory = commitChapterResult(task, course, plan, docs, cp, i,
                                    requirement, pack, out, rewritten, firstRows, warnings);
                            memories.add(memory);

                            if (useAsyncReview) {
                                final String chapterName = cp.chapter();
                                final String chapterHtml = out.html();
                                final Map<String, String> chapterCitations = cp.citations();
                                reviewFutures.add(CompletableFuture.runAsync(() -> {
                                    try {
                                        List<ReviewFinding> llmFindings = llmReview(ownerId, taskId,
                                                chapterName, chapterHtml, chapterCitations,
                                                spec.language());
                                        synchronized (commitLock) {
                                            persistFindings(taskId, chapterName, llmFindings);
                                        }
                                    } catch (Throwable t) {
                                        reviewError.compareAndSet(null, t);
                                    }
                                }, reviewPool));
                            }
                        } finally {
                            unmarkChapterRunning(taskId, i);
                        }
                    }
                } else {
                    String baseCrossMemory = MemoryCompressor.render(memories, 1200, spec.isEnglish());
                    int poolSize = Math.min(chapterConcurrency, pendingIndices.size());
                    long warmupDeadline = System.currentTimeMillis() + cacheWarmupMs;
                    ExecutorService chapterPool = Executors.newFixedThreadPool(poolSize, r -> {
                        Thread t = new Thread(r, "examhelper-write-worker");
                        t.setDaemon(true);
                        return t;
                    });
                    try {
                        List<CompletableFuture<Void>> chapterFutures = new ArrayList<>();
                        for (int pos = 0; pos < pendingIndices.size(); pos++) {
                            final int idx = pendingIndices.get(pos);
                            final boolean staggerWarmup = pos > 0 && cacheWarmupMs > 0;
                            chapterFutures.add(CompletableFuture.runAsync(() -> {
                                markChapterRunning(taskId, idx);
                                try {
                                    if (chapterError.get() != null || stopReasonRef.get() != null) {
                                        return;
                                    }
                                    if (staggerWarmup) {
                                        long waitMs = warmupDeadline - System.currentTimeMillis();
                                        if (waitMs > 0) {
                                            try {
                                                Thread.sleep(waitMs);
                                            } catch (InterruptedException ie) {
                                                Thread.currentThread().interrupt();
                                                return;
                                            }
                                        }
                                        if (chapterError.get() != null || stopReasonRef.get() != null) {
                                            return;
                                        }
                                    }
                                    String candidate = taskStopCandidate(taskId, ownerId);
                                    if (candidate != null) {
                                        stopReasonRef.compareAndSet(null, candidate);
                                        return;
                                    }
                                    PlanChapter cp = plan.chapters().get(idx);
                                    List<ChunkRow> chunks = resolveChunks(cp.chunkIds());
                                    if (chunks.isEmpty()) {
                                        return;
                                    }
                                    PracticeRequirement requirement = practiceAllowed
                                            && cp.practiceCount() > 0
                                            ? spec.requirementFor(cp.practiceCount())
                                            : PracticeRequirement.none();
                                    PracticeGenerationService.Pack pack = packsByIndex.get(idx);
                                    CitationMap citations = CitationMap.ofMap(cp.citations());
                                    String chapterOutline = buildChapterOutline(
                                            chapterAllChunks.getOrDefault(cp.chapter(), List.of()),
                                            cp.chunkIds(), docs, kpByChunk, spec.isEnglish());
                                    PromptBuilder.Prompt prompt = promptBuilder.build(course,
                                            executeRequest, cp.chapter(),
                                            cp.depth() == null ? "standard" : cp.depth(),
                                            requirement, false, chunks, docs, citations,
                                            baseCrossMemory, "LOOKUP".equals(course.type()),
                                            pack.materials(), chapterOutline, globalSkeleton,
                                            spec.language());

                                    WriterOutput out = write(ownerId, task, cp.chapter(), prompt,
                                            chunks, docs, citations, warnings, spec.language());
                                    if (out == null) {
                                        stopReasonRef.compareAndSet(null,
                                                taskStopCandidate(taskId, ownerId));
                                        return;
                                    }
                                    out = supplementPracticesIfShort(ownerId, task, cp, requirement,
                                            pack, prompt, out, spec.language());
                                    if (out.inputTokens() > 0) {
                                        llmSections.incrementAndGet();
                                    }

                                    List<ReviewFinding> firstFindings = new ArrayList<>(
                                            ReviewRules.check(cp.chapter(), out.html(),
                                                    cp.citations(), db::getChunk, db::getDocument,
                                                    spec.language()));
                                    firstFindings.addAll(practiceReviewRules.check(cp.chapter(),
                                            requirement, out.practices(), pack.unitsBySlot(), false,
                                            spec.language()));
                                    if (!asyncReview) {
                                        firstFindings.addAll(llmReview(ownerId, taskId,
                                                cp.chapter(), out.html(), cp.citations(),
                                                spec.language()));
                                    }

                                    boolean rewritten = false;
                                    WriterOutput finalOut = out;
                                    List<ReviewFinding> afterFindings = null;
                                    boolean fatalBeforeRewrite = hasFatal(firstFindings);
                                    int claimedOrder = 0;
                                    if (fatalBeforeRewrite
                                            && tryClaimRewrite(rewriteCounter, maxRewrite)) {
                                        claimedOrder = rewriteCounter.get();
                                        synchronized (commitLock) {
                                            db.setTaskRewriteCount(taskId, Math.max(
                                                    db.getTaskRewriteCount(taskId), claimedOrder));
                                        }
                                        WriterOutput rewrittenOut = rewrite(ownerId, task,
                                                cp.chapter(), prompt, firstFindings, warnings,
                                                spec.language());
                                        if (rewrittenOut != null) {
                                            finalOut = supplementPracticesIfShort(ownerId, task, cp,
                                                    requirement, pack, prompt, rewrittenOut,
                                                    spec.language());
                                            rewritten = true;
                                            afterFindings = new ArrayList<>(ReviewRules.check(
                                                    cp.chapter(), finalOut.html(), cp.citations(),
                                                    db::getChunk, db::getDocument, spec.language()));
                                            afterFindings.addAll(practiceReviewRules.check(
                                                    cp.chapter(), requirement,
                                                    finalOut.practices(), pack.unitsBySlot(),
                                                    false, spec.language()));
                                        }
                                    }

                                    synchronized (commitLock) {
                                        List<ReviewFindingRow> firstRows = persistFindings(
                                                taskId, cp.chapter(), firstFindings);
                                        if (rewritten && afterFindings != null) {
                                            resolveDisappeared(firstRows, afterFindings);
                                            persistNew(taskId, cp.chapter(), afterFindings, firstRows);
                                            long remaining = afterFindings.stream()
                                                    .filter(ReviewFinding::fatal).count();
                                            warnings.add("章节「" + cp.chapter()
                                                    + "」存在致命质检问题，已自动重写（任务累计 "
                                                    + claimedOrder + "/" + maxRewrite + " 次）"
                                                    + (remaining > 0
                                                    ? "，仍有 " + remaining + " 项未解决" : "，已修复"));
                                            db.insertTaskEvent(taskId, "REVIEW", "OK",
                                                    "REWRITTEN", 0);
                                        } else if (fatalBeforeRewrite) {
                                            warnings.add("章节「" + cp.chapter()
                                                    + "」存在致命质检问题，但任务重写上限（"
                                                    + maxRewrite + " 次）已用尽或未开启，仅保留质检标记");
                                            db.insertTaskEvent(taskId, "REVIEW", "WARN",
                                                    "REWRITE_LIMIT_REACHED", 0);
                                        }

                                        commitChapterResult(task, course, plan, docs, cp, idx,
                                                requirement, pack, finalOut, rewritten, firstRows,
                                                warnings);
                                        if (useAsyncReview) {
                                            final String chapterName = cp.chapter();
                                            final String chapterHtml = finalOut.html();
                                            final Map<String, String> chapterCitations =
                                                    cp.citations();
                                            reviewFutures.add(CompletableFuture.runAsync(() -> {
                                                try {
                                                    List<ReviewFinding> llmFindings = llmReview(
                                                            ownerId, taskId, chapterName,
                                                            chapterHtml, chapterCitations,
                                                            spec.language());
                                                    synchronized (commitLock) {
                                                        persistFindings(taskId, chapterName,
                                                                llmFindings);
                                                    }
                                                } catch (Throwable t) {
                                                    reviewError.compareAndSet(null, t);
                                                }
                                            }, reviewPool));
                                        }
                                    }
                                } catch (Throwable t) {
                                    chapterError.compareAndSet(null, t);
                                } finally {
                                    unmarkChapterRunning(taskId, idx);
                                }
                            }, chapterPool));
                        }
                        for (CompletableFuture<Void> future : chapterFutures) {
                            try {
                                future.join();
                            } catch (CompletionException ce) {
                                chapterError.compareAndSet(null,
                                        ce.getCause() == null ? ce : ce.getCause());
                            }
                        }
                    } finally {
                        chapterPool.shutdownNow();
                    }
                }

                // 等待异步 Reviewer 全部落库（确保 tokensUsed / review_finding / traces 完整）
                for (CompletableFuture<Void> rf : List.copyOf(reviewFutures)) {
                    if (chapterError.get() != null) {
                        rf.cancel(false);
                    }
                    try {
                        rf.join();
                    } catch (Throwable ignored) {
                        // 异常已通过 reviewError 捕获
                    }
                }
            } finally {
                if (reviewPool != null) {
                    reviewPool.shutdownNow();
                }
            }

            if (chapterError.get() != null) {
                rethrowThrowable(chapterError.get());
            }
            if (reviewError.get() != null) {
                rethrowThrowable(reviewError.get());
            }

            String candidateStop = stopReasonRef.get();
            if (candidateStop == null) {
                candidateStop = db.pendingTaskStopReason(taskId);
            }
            if (candidateStop != null) {
                partial = true;
                stopReason = candidateStop;
                warnings.add(stopWarning(candidateStop));
                recordStopEvent(taskId, candidateStop);
            }

            writeGuide(task, course, plan, docs);

            Plan finalPlan = new Plan(llmSections.get() > 0 ? "llm" : "offline", plan.chapters());

            PlanSpec finalSpec = spec;
            List<String> warningSnapshot;
            synchronized (warnings) {
                warningSnapshot = new ArrayList<>(warnings);
            }
            db.setTaskPlan(taskId, planJson(finalPlan, warningSnapshot, finalSpec, globalSkeleton));
            int tokensUsed = db.totalTokens(taskId).total();
            db.setTaskTokensUsed(taskId, tokensUsed);
            String finalStatus = partial ? "PARTIAL" : "DONE";
            db.finishTask(taskId, finalStatus, null, stopReason, tokensUsed,
                    System.currentTimeMillis());
            log.info("任务完成 {}，状态 {}，章节 {}，LLM 章节 {}，warning {}",
                    taskId, finalStatus, plan.chapters().size(), llmSections.get(),
                    warningSnapshot.size());
        } catch (Exception e) {
            String errorCode = e instanceof com.examhelper.llm.ModelLimitException limit
                    ? limit.errorCode()
                    : (e instanceof ModelOutputException ? "MODEL_OUTPUT_INVALID"
                    : (e instanceof com.examhelper.llm.LlmUnavailableException
                    ? "LLM_UNAVAILABLE" : "TASK_FAILED"));
            log.error("生成任务失败 {} code={}", taskId, errorCode, e);
            writeGuideIfAny(taskId);
            String failureMessage = e.getMessage() == null ? e.toString() : e.getMessage();
            if ("MODEL_OUTPUT_LIMIT".equals(errorCode)) {
                failureMessage = "模型服务截断了输出；应用未设置单次输出 token 上限。请缩小生成范围、降低深度或更换模型后重试。已完成章节仍可阅读。";
            } else if ("MODEL_CONTEXT_EXCEEDED".equals(errorCode)) {
                failureMessage = "单次材料超过模型上下文上限；请缩小章节范围或降低深度后重试。已完成章节仍可阅读。";
            }
            db.finishTask(taskId, "FAILED", failureMessage, null,
                    db.totalTokens(taskId).total(), System.currentTimeMillis());
            db.setTaskErrorCode(taskId, errorCode);
        } finally {
            runningChapters.remove(taskId);
        }
    }

    private void writeGuide(TaskRow task, Course course, Plan plan,
                            Map<String, DocumentRow> docs) throws Exception {
        String html = assembler.assemble(course, task, db.listSections(task.id()), docs,
                plan.chapters());
        Path out = Path.of(props.dataDir(), "output", task.id() + ".html");
        Files.createDirectories(out.getParent());
        Files.writeString(out, html);
        db.setTaskOutput(task.id(), out.toString());
    }

    /** 启动恢复或异常终止：把已落库章节重新组装，保留可读产物。 */
    public void flushGuide(String taskId) {
        writeGuideIfAny(taskId);
    }

    private void writeGuideIfAny(String taskId) {
        try {
            TaskRow task = db.getTask(taskId);
            if (task == null || db.listSections(taskId).isEmpty()) {
                return;
            }
            Course course = db.getCourse(task.courseId());
            if (course == null) {
                return;
            }
            String planJson = db.getTaskPlan(taskId);
            Plan plan = planJson == null || planJson.isBlank()
                    ? new Plan("offline", List.of()) : parsePlan(planJson);
            Map<String, DocumentRow> docs = new LinkedHashMap<>();
            db.listDocuments(task.courseId()).forEach(doc -> docs.put(doc.id(), doc));
            writeGuide(task, course, plan, docs);
        } catch (Exception e) {
            log.warn("保留已完成章节产物失败 task={}: {}", taskId, e.toString());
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

    /** 为本章未选入精读的页面生成紧凑索引清单（上限 3200 字符），严禁含 [S] 槽位。 */
    static String buildChapterOutline(List<ChunkRow> chapterChunks, List<String> selectedChunkIds,
                                      Map<String, DocumentRow> docs,
                                      Map<String, List<String>> kpByChunk) {
        return buildChapterOutline(chapterChunks, selectedChunkIds, docs, kpByChunk, false);
    }

    static String buildChapterOutline(List<ChunkRow> chapterChunks, List<String> selectedChunkIds,
                                      Map<String, DocumentRow> docs,
                                      Map<String, List<String>> kpByChunk, boolean english) {
        if (chapterChunks == null || chapterChunks.isEmpty()) {
            return "";
        }
        Set<String> selected = selectedChunkIds == null ? Set.of() : new HashSet<>(selectedChunkIds);
        Map<String, Integer> docOrder = new HashMap<>();
        for (ChunkRow c : chapterChunks) {
            docOrder.putIfAbsent(c.documentId(), docOrder.size());
        }
        List<ChunkRow> remaining = new ArrayList<>();
        for (ChunkRow c : chapterChunks) {
            if (!selected.contains(c.id())) {
                remaining.add(c);
            }
        }
        if (remaining.isEmpty()) {
            return "";
        }
        remaining.sort(java.util.Comparator
                .comparingInt((ChunkRow c) -> docOrder.getOrDefault(c.documentId(), Integer.MAX_VALUE))
                .thenComparingInt(ChunkRow::locStart)
                .thenComparingInt(ChunkRow::seq));

        List<String> lines = new ArrayList<>(remaining.size());
        int totalChars = 0;
        for (ChunkRow c : remaining) {
            String line = formatOutlineLine(c, docs, kpByChunk, english);
            lines.add(line);
            totalChars += line.length() + 1;
        }
        int maxChars = 3200;
        if (totalChars <= maxChars) {
            return String.join("\n", lines);
        }

        String footer = english
                ? "\n(This chapter has " + chapterChunks.size() + " pages total; "
                + (chapterChunks.size() - remaining.size())
                + " read in full, remaining summaries sampled by chapter flow)"
                : "\n（本章共 " + chapterChunks.size() + " 页，已精读 "
                + (chapterChunks.size() - remaining.size())
                + " 页，其余摘要已按章节脉络抽样列出）";
        int budget = maxChars - footer.length();
        if (budget <= 0) {
            return "";
        }
        Set<Integer> chosen = new java.util.TreeSet<>();
        int used = 0;
        // 先均布抽取必会/常考块
        List<Integer> important = new ArrayList<>();
        for (int i = 0; i < remaining.size(); i++) {
            String p = remaining.get(i).priority();
            if ("必会".equals(p) || "常考".equals(p)) {
                important.add(i);
            }
        }
        used = sampleIndicesIntoBudget(important, lines, chosen, used, budget);
        // 再从全部剩余页按均匀步长补齐脉络
        if (used < budget) {
            List<Integer> allIndices = new ArrayList<>(remaining.size());
            for (int i = 0; i < remaining.size(); i++) {
                if (!chosen.contains(i)) {
                    allIndices.add(i);
                }
            }
            sampleIndicesIntoBudget(allIndices, lines, chosen, used, budget);
        }
        if (chosen.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (int idx : chosen) {
            if (!out.isEmpty()) {
                out.append('\n');
            }
            out.append(lines.get(idx));
        }
        out.append(footer);
        return out.toString();
    }

    private static int sampleIndicesIntoBudget(List<Integer> candidates, List<String> lines,
                                               Set<Integer> chosen, int used, int budget) {
        if (candidates.isEmpty()) {
            return used;
        }
        int n = candidates.size();
        int step = Math.max(1, n / 24);
        for (int offset = 0; offset < step; offset++) {
            for (int pos = offset; pos < n; pos += step) {
                int idx = candidates.get(pos);
                if (chosen.contains(idx)) {
                    continue;
                }
                int add = lines.get(idx).length() + (chosen.isEmpty() ? 0 : 1);
                if (used + add > budget) {
                    continue;
                }
                chosen.add(idx);
                used += add;
            }
        }
        return used;
    }

    private static String formatOutlineLine(ChunkRow c, Map<String, DocumentRow> docs,
                                            Map<String, List<String>> kpByChunk, boolean english) {
        DocumentRow doc = docs == null ? null : docs.get(c.documentId());
        String relPath = doc == null || doc.relPath() == null
                ? (english ? "Unknown File" : "未知文件") : doc.relPath();
        int slash = relPath.lastIndexOf('/');
        String shortName = slash >= 0 ? relPath.substring(slash + 1) : relPath;
        String unit = english ? PromptBuilder.locUnitEn(c.locKind()) : PromptBuilder.locUnit(c.locKind());
        String rawPriority = c.priority() == null || c.priority().isBlank() ? "了解" : c.priority();
        String priority = english ? switch (rawPriority) {
            case "必会" -> "Core";
            case "常考" -> "High-Freq";
            case "查表定位" -> "Ref";
            default -> "Context";
        } : rawPriority;
        String rawSummary = c.summary() == null ? "" : c.summary().replaceAll("\\s+", " ").strip();
        rawSummary = CITATION.matcher(rawSummary).replaceAll("");
        if (rawSummary.length() > 90) {
            rawSummary = rawSummary.substring(0, 90) + "…";
        }
        StringBuilder line = new StringBuilder();
        if (english) {
            line.append("- ").append(shortName).append(" · ").append(unit).append(" ")
                    .append(c.locStart()).append(" [").append(priority).append("]: ")
                    .append(rawSummary);
        } else {
            line.append("- 《").append(shortName).append("》第 ").append(c.locStart())
                    .append(" ").append(unit).append(" [").append(priority).append("]：")
                    .append(rawSummary);
        }
        List<String> kps = kpByChunk == null ? List.of() : kpByChunk.getOrDefault(c.id(), List.of());
        if (!kps.isEmpty()) {
            List<String> cleanKps = kps.stream()
                    .map(s -> CITATION.matcher(s).replaceAll("").strip())
                    .filter(s -> !s.isEmpty())
                    .limit(4)
                    .toList();
            if (!cleanKps.isEmpty()) {
                if (english) {
                    line.append(" (keywords: ").append(String.join(", ", cleanKps)).append(")");
                } else {
                    line.append("（关键词：").append(String.join("、", cleanKps)).append("）");
                }
            }
        }
        return line.toString();
    }

    // ---------------- Reviewer ----------------

    private List<ReviewFinding> llmReview(String ownerId, String taskId, String chapter, String html,
                                          Map<String, String> slotToChunk, String language) {
        if (!reviewLlmEnabled()) {
            return List.of();
        }
        try {
            int maxHtmlChars = props.review() == null || props.review().maxHtmlChars() <= 0
                    ? 24000 : props.review().maxHtmlChars();
            List<ReviewFinding> findings = llmReviewer.review(ownerId, taskId, chapter, html,
                    slotToChunk, db::getChunk, db::getDocument,
                    props.review().contextChars(), maxHtmlChars, severeRules(), language);
            db.insertTaskEvent(taskId, "REVIEW", "OK", "LLM_REVIEWED", 0);
            return findings;
        } catch (com.examhelper.llm.ModelLimitException e) {
            throw e;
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
                               List<String> warnings, String language) {
        if (llm.available()) {
            return writeStructured(ownerId, task, chapter, prompt.system(), prompt.user(), warnings,
                    language);
        }
        if (testFallback()) {
            return offline(chapter, chunks, docs, citations, language);
        }
        throw new com.examhelper.llm.LlmUnavailableException("LLM 不可用");
    }

    /** 题量不足时做一次轻量定向补题调用，高命中复用原前缀缓存，避免整章重写或退化为 0 题。 */
    private WriterOutput supplementPracticesIfShort(String ownerId, TaskRow task, PlanChapter cp,
                                                      PracticeRequirement requirement,
                                                      PracticeGenerationService.Pack pack,
                                                      PromptBuilder.Prompt prompt,
                                                      WriterOutput out, String language) {
        if (out == null || requirement == null || requirement.minimum() <= 0
                || out.practices().size() >= requirement.minimum()) {
            return out;
        }
        if (!llm.available() || taskStopCandidate(task.id(), ownerId) != null) {
            return out;
        }
        int required = (int) Math.min(Integer.MAX_VALUE, requirement.minimum());
        int missing = required - out.practices().size();
        if (missing <= 0) {
            return out;
        }

        List<WriterPractice> merged = new ArrayList<>(out.practices());
        Set<String> seenStems = new HashSet<>();
        Set<String> seenIdentities = new HashSet<>();
        Set<String> usedPSlots = new HashSet<>();
        Set<String> usedFamilies = new HashSet<>();
        Map<String, QuestionUnit> unitsBySlot = pack == null || pack.unitsBySlot() == null
                ? Map.of() : pack.unitsBySlot();

        StringBuilder existingSummary = new StringBuilder();
        for (WriterPractice existing : merged) {
            String stemKey = ChapterNameMatcher.normalize(existing.stem());
            if (!stemKey.isEmpty()) {
                seenStems.add(stemKey);
            }
            if (existing.identityText() != null && !existing.identityText().isBlank()) {
                seenIdentities.add(existing.identityText().strip());
            }
            for (String pSlot : existing.pSlots()) {
                usedPSlots.add(pSlot);
                QuestionUnit u = unitsBySlot.get(pSlot);
                if (u != null && u.familyId() != null) {
                    usedFamilies.add(u.familyId());
                }
            }
            existingSummary.append("- ").append(abbreviate(existing.stem().replace('\n', ' ')))
                    .append('\n');
        }

        List<String> unusedPSlots = new ArrayList<>();
        if (pack != null && pack.materials() != null) {
            for (PromptBuilder.PracticeMaterial material : pack.materials()) {
                if (!usedPSlots.contains(material.slot())
                        && (material.familyId() == null || !usedFamilies.contains(material.familyId()))) {
                    unusedPSlots.add(material.slot());
                }
            }
        }

        boolean english = "en".equalsIgnoreCase(language);
        StringBuilder instruction = new StringBuilder();
        if (english) {
            instruction.append("\n\n[Practice Supplement Requirement]\n")
                    .append("The chapter body is complete. Do NOT output <<<CONTENT>>> / <<<MEMORY>>> / <<<CITATIONS>>>. ")
                    .append("Output ONLY a valid JSON array containing exactly ").append(missing)
                    .append(" additional non-duplicate items in English (total required: ").append(required)
                    .append(", currently have: ").append(merged.size()).append(").\n");
            if (!existingSummary.isEmpty()) {
                instruction.append("Already delivered items (do NOT repeat):\n").append(existingSummary);
            }
            if (!unusedPSlots.isEmpty()) {
                instruction.append("Unused bank candidate slots: ").append(String.join(", ", unusedPSlots))
                        .append(" (prefer sourceKind=\"BANK\" and translate any non-English stem/answer/analysis into English; supplement any remainder with grounded SELF items from [S1]..[Sn]).\n");
            } else {
                instruction.append("No unused P bank slots remain; write all remaining items as grounded SELF items from [S1]..[Sn] ")
                        .append("(sourceKind=\"SELF\", bankCategory=null, processing=null, answerOrigin=\"MODEL_DERIVED\", pSlots=[], sSlots=[\"S...\"]).\n");
            }
            instruction.append("Note: Output ONLY a strict JSON array in English (no untranslated Chinese prose); double-escape any LaTeX backslashes inside JSON strings.");
        } else {
            instruction.append("\n\n【练习题补齐要求】\n")
                    .append("本章正文已编写完成，本次无需输出 <<<CONTENT>>> / <<<MEMORY>>> / <<<CITATIONS>>>，")
                    .append("只输出一个标准 JSON 数组，包含补齐所需的恰好 ").append(missing)
                    .append(" 道非重复练习题（共需 ").append(required).append(" 道，当前已有 ")
                    .append(merged.size()).append(" 道）。\n");
            if (!existingSummary.isEmpty()) {
                instruction.append("已交付题目（严禁重复）：\n").append(existingSummary);
            }
            if (!unusedPSlots.isEmpty()) {
                instruction.append("尚未使用的题库候选槽位：").append(String.join("、", unusedPSlots))
                        .append("（可优先选用并设 sourceKind=\"BANK\"；仍不足部分依据本章 [S1]..[Sn] 自编 SELF 题补齐）。\n");
            } else {
                instruction.append("当前无可用 P 题库候选，请全部依据本章 [S1]..[Sn] 自编非重复练习题")
                        .append("（sourceKind=\"SELF\"、bankCategory=null、processing=null、")
                        .append("answerOrigin=\"MODEL_DERIVED\"、pSlots=[]、sSlots=[\"S...\"]）。\n");
            }
            instruction.append("注意：只输出标准 JSON 数组，JSON 字符串中的 LaTeX 反斜杠必须双写（例如 \"\\\\(\\\\frac{1}{2}\\\\)\"）。");
        }

        LlmClient.LlmResult result;
        List<WriterPractice> candidates;
        try {
            result = llm.chat(ownerId, task.id(), "Writer", cp.chapter(), "pro",
                    prompt.system(), prompt.user() + instruction, false);
            candidates = parsePracticesSection(result.content());
        } catch (Exception e) {
            log.warn("章节「{}」定向补题失败，保留原有 {} 道题: {}",
                    cp.chapter(), merged.size(), abbreviate(e.getMessage()));
            db.insertTaskEvent(task.id(), "WRITE", "WARN", "PRACTICE_SUPPLEMENT_FAILED", 0);
            return out;
        }

        int added = 0;
        Map<String, String> validCitations = cp.citations() == null ? Map.of() : cp.citations();
        for (WriterPractice candidate : candidates) {
            if (added >= missing) {
                break;
            }
            WriterPractice normalized = sanitizeSupplementedPractice(
                    candidate, seenStems, seenIdentities, usedPSlots, usedFamilies,
                    unitsBySlot, validCitations);
            if (normalized != null) {
                merged.add(normalized);
                added++;
            }
        }
        if (added > 0) {
            db.insertTaskEvent(task.id(), "WRITE", "OK", "PRACTICE_SUPPLEMENTED", 0);
            log.info("章节「{}」定向补题完成：原有 {} 道，补入 {} 道，共 {} 道",
                    cp.chapter(), out.practices().size(), added, merged.size());
        } else {
            db.insertTaskEvent(task.id(), "WRITE", "WARN", "PRACTICE_SUPPLEMENT_FAILED", 0);
        }
        return new WriterOutput(out.html(), out.memory(), out.citations(), merged,
                out.inputTokens() + result.promptTokens(),
                out.outputTokens() + result.completionTokens());
    }

    private static WriterPractice sanitizeSupplementedPractice(
            WriterPractice candidate, Set<String> seenStems, Set<String> seenIdentities,
            Set<String> usedPSlots, Set<String> usedFamilies,
            Map<String, QuestionUnit> unitsBySlot, Map<String, String> validCitations) {
        if (candidate == null || candidate.stem() == null || candidate.stem().isBlank()) {
            return null;
        }
        String stemKey = ChapterNameMatcher.normalize(candidate.stem());
        String idKey = candidate.identityText() == null ? "" : candidate.identityText().strip();
        if ((!stemKey.isEmpty() && seenStems.contains(stemKey))
                || (!idKey.isEmpty() && seenIdentities.contains(idKey))) {
            return null;
        }

        List<String> validSSlots = new ArrayList<>();
        for (String sSlot : candidate.sSlots()) {
            if (validCitations.containsKey(sSlot) && !validSSlots.contains(sSlot)) {
                validSSlots.add(sSlot);
            }
        }

        WriterPractice sanitized;
        if (candidate.sourceKind() == PracticeSourceKind.BANK) {
            if (candidate.pSlots().isEmpty()) {
                return null;
            }
            QuestionUnit firstUnit = null;
            List<String> candidateFamilies = new ArrayList<>();
            for (String pSlot : candidate.pSlots()) {
                QuestionUnit unit = unitsBySlot.get(pSlot);
                if (unit == null || usedPSlots.contains(pSlot)
                        || (unit.familyId() != null && usedFamilies.contains(unit.familyId()))) {
                    return null;
                }
                if (firstUnit == null) {
                    firstUnit = unit;
                }
                if (unit.familyId() != null) {
                    candidateFamilies.add(unit.familyId());
                }
            }
            if (firstUnit == null) {
                return null;
            }
            usedPSlots.addAll(candidate.pSlots());
            usedFamilies.addAll(candidateFamilies);
            PracticeProcessing processing = candidate.processing() == null
                    ? PracticeProcessing.ADAPTED : candidate.processing();
            sanitized = new WriterPractice(candidate.stem(), candidate.answer(), candidate.analysis(),
                    PracticeSourceKind.BANK, firstUnit.sourceRole(), processing,
                    candidate.answerOrigin(), candidate.pSlots(), validSSlots,
                    candidate.identityText());
        } else {
            if (validSSlots.isEmpty() && !validCitations.isEmpty()) {
                validSSlots.add(validCitations.keySet().iterator().next());
            }
            sanitized = new WriterPractice(candidate.stem(), candidate.answer(), candidate.analysis(),
                    PracticeSourceKind.SELF, null, null, candidate.answerOrigin(),
                    List.of(), validSSlots, candidate.identityText());
        }

        if (!stemKey.isEmpty()) {
            seenStems.add(stemKey);
        }
        if (!idKey.isEmpty()) {
            seenIdentities.add(idKey);
        }
        return sanitized;
    }

    private SectionMemory commitChapterResult(TaskRow task, Course course, Plan plan,
                                              Map<String, DocumentRow> docs, PlanChapter cp,
                                              int chapterIndex, PracticeRequirement requirement,
                                              PracticeGenerationService.Pack pack, WriterOutput out,
                                              boolean rewritten, List<ReviewFindingRow> firstRows,
                                              List<String> warnings) {
        String taskId = task.id();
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
                    String unitId = PracticeRepository.resolveSlotTarget(item.slotTargets(), "P", slot);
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
                    targets.put("P:" + slot, unit.unitId());
                    if (familyId == null) {
                        familyId = unit.familyId();
                    }
                }
            }
            for (String slot : practice.sSlots()) {
                String chunkId = cp.citations().get(slot);
                if (chunkId != null) {
                    targets.put("S:" + slot, chunkId);
                }
            }
            items.add(new PracticeRepository.BatchItem(practice, familyId, targets,
                    false, null, null));
        }
        items.addAll(reuse);

        List<String> citedSlots = citedSlots(out.html());
        SectionMemory memory = MemoryCompressor.compress(cp.chapter(), out.html(),
                out.memory(), citedSlots);
        SectionRow section = new SectionRow(Json.id(), taskId, chapterIndex, cp.chapter(),
                out.html(), memory.toJson(), out.inputTokens(), out.outputTokens());
        practiceRepository.commitChapter(taskId,
                new PracticeRepository.ChapterCommit(section, chapterIndex, pack.retrievalStatus(),
                        pack.latencyMs(), rewritten,
                        (int) practiceFinal.stream().filter(ReviewFinding::fatal).count(),
                        items));
        db.markSectionReview(taskId, chapterIndex, rewritten);
        try {
            writeGuide(task, course, plan, docs);
        } catch (Exception e) {
            warnings.add("章节「" + cp.chapter() + "」已生成，但指南暂未更新："
                    + abbreviate(e.getMessage()));
        }
        return memory;
    }

    private static boolean tryClaimRewrite(AtomicInteger counter, int maxRewrite) {
        while (true) {
            int current = counter.get();
            if (current >= maxRewrite) {
                return false;
            }
            if (counter.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    private static void rethrowThrowable(Throwable t) {
        if (t instanceof RuntimeException re) {
            throw re;
        }
        if (t instanceof Error err) {
            throw err;
        }
        throw new RuntimeException(t);
    }

    /** 零模型调用构建全课知识骨架，放进 coursePrefix 以统一跨章上下文并拉高前缀缓存命中。 */
    static String buildGlobalSkeleton(List<PlanChapter> chapters,
                                      Map<String, List<ChunkRow>> chapterAllChunks,
                                      Map<String, List<String>> kpByChunk) {
        return buildGlobalSkeleton(chapters, chapterAllChunks, kpByChunk, false);
    }

    static String buildGlobalSkeleton(List<PlanChapter> chapters,
                                      Map<String, List<ChunkRow>> chapterAllChunks,
                                      Map<String, List<String>> kpByChunk, boolean english) {
        if (chapters == null || chapters.size() <= 1) {
            return "";
        }
        int maxChars = 1500;
        StringBuilder sb = new StringBuilder();
        for (PlanChapter pc : chapters) {
            List<ChunkRow> chChunks = chapterAllChunks == null
                    ? List.of() : chapterAllChunks.getOrDefault(pc.chapter(), List.of());
            Set<String> points = new LinkedHashSet<>();
            for (ChunkRow c : chChunks) {
                List<String> kps = kpByChunk == null
                        ? List.of() : kpByChunk.getOrDefault(c.id(), List.of());
                for (String kp : kps) {
                    String clean = CITATION.matcher(kp == null ? "" : kp).replaceAll("").strip();
                    if (!clean.isEmpty()) {
                        points.add(clean);
                    }
                    if (points.size() >= 6) {
                        break;
                    }
                }
                if (points.size() >= 6) {
                    break;
                }
            }
            if (points.isEmpty()) {
                for (ChunkRow c : chChunks) {
                    String sum = c.summary() == null ? ""
                            : CITATION.matcher(c.summary()).replaceAll("")
                            .replaceAll("\\s+", " ").strip();
                    if (!sum.isEmpty()) {
                        points.add(sum.length() > 36 ? sum.substring(0, 36) + "…" : sum);
                    }
                    if (points.size() >= 4) {
                        break;
                    }
                }
            }
            String line = "- " + pc.chapter()
                    + (points.isEmpty() ? "" : (english ? ": " : "：")
                    + String.join(english ? ", " : "、", points)) + "\n";
            if (sb.length() + line.length() > maxChars) {
                break;
            }
            sb.append(line);
        }
        return sb.toString().strip();
    }

    /** 打回只追加"修正要求 + 致命问题清单"，不重发历史或其他章材料。 */
    private WriterOutput rewrite(String ownerId, TaskRow task, String chapter,
                                 PromptBuilder.Prompt prompt, List<ReviewFinding> findings,
                                 List<String> warnings, String language) {
        boolean english = "en".equalsIgnoreCase(language);
        StringBuilder fix = new StringBuilder();
        if (english) {
            fix.append("\n\n[Revision Required]\nThe previous draft failed these fatal checks. Fix every item below ");
            fix.append("while preserving the exact 4-section delimiter format (<<<CONTENT>>> / <<<MEMORY>>> / <<<CITATIONS>>> / <<<PRACTICES>>>):\n");
        } else {
            fix.append("\n\n【修正要求】\n上一版存在下列致命问题，必须逐条修正，");
            fix.append("并保持同样的四段标记结构（<<<CONTENT>>> / <<<MEMORY>>> / <<<CITATIONS>>> / <<<PRACTICES>>>）：\n");
        }
        for (ReviewFinding f : findings) {
            if (f.fatal()) {
                fix.append("- ").append(f.rule()).append(": ").append(f.message()).append("\n");
            }
        }
        if (english) {
            fix.append("Mandatory reminder: The entire revised output—including the ## chapter title, ")
                    .append("all headings, prose, tables, <<<MEMORY>>>, and every practice stem/answer/analysis—")
                    .append("MUST be written 100% in natural academic English (translate all Chinese source excerpts and bank items).\n");
        }
        try {
            return writeStructured(ownerId, task, chapter, prompt.system(), prompt.user() + fix,
                    warnings, language);
        } catch (ModelOutputException | com.examhelper.llm.ModelLimitException e) {
            throw e;
        } catch (Exception e) {
            if (testFallback()) {
                log.warn("章节「{}」测试桩重写失败，保留首版：{}", chapter, e.toString());
                warnings.add("章节「" + chapter + "」重写失败，保留首版内容");
                return null;
            }
            throw new com.examhelper.llm.LlmUnavailableException("重写模型不可用", e);
        }
    }

    /** 仅输出格式问题允许修正一次；不重复截断/网络失败，不把非法转义宽松解析成损坏公式。 */
    private WriterOutput writeStructured(String ownerId, TaskRow task, String chapter,
                                          String system, String user, List<String> warnings,
                                          String language) {
        boolean english = "en".equalsIgnoreCase(language);
        int inputTokens = 0;
        int outputTokens = 0;
        String formatErrorHint = "";
        for (int attempt = 0; attempt < 2; attempt++) {
            if (attempt > 0 && taskStopCandidate(task.id(), ownerId) != null) {
                return null;
            }
            String correction = attempt == 0 ? "" : (english ? """


                    [Output Format Repair] The previous output failed parsing (%s). Regenerate the full chapter strictly following the 4-section delimiter protocol (<<<CONTENT>>> / <<<MEMORY>>> / <<<CITATIONS>>> / <<<PRACTICES>>>). Do NOT wrap the body in JSON or outer ``` code fences.
                    """.formatted(formatErrorHint) : """


                    【输出格式修正】上一次返回的章节格式未通过解析（%s）。请根据本章材料重新输出完整内容，
                    保持原定章节范围与题量，严格使用四段标记（<<<CONTENT>>> / <<<MEMORY>>> / <<<CITATIONS>>> / <<<PRACTICES>>>），
                    不要用 JSON 包裹正文，也不要在最外层套 ``` 代码块；正文公式直接写单反斜杠 \\(...\\) 与 \\[...\\]。
                    """.formatted(formatErrorHint));
            // Writer 采用分段文本协议，关闭 json_object 模式以彻底避免 LaTeX 反斜杠转义冲突。
            LlmClient.LlmResult result = llm.chat(ownerId, task.id(), "Writer", chapter, "pro",
                    system, user + correction, false);
            inputTokens += result.promptTokens();
            outputTokens += result.completionTokens();
            WriterOutput parsed;
            try {
                parsed = parseWriter(result.content());
            } catch (IllegalArgumentException | IllegalStateException e) {
                if (attempt > 0) {
                    throw new ModelOutputException(e);
                }
                formatErrorHint = abbreviate(e.getMessage());
                // 不记录完整模型输出或解析器上下文，避免把资料正文写入日志。
                log.warn("章节「{}」Writer 输出格式异常，将修正一次: {}", chapter, formatErrorHint);
                db.insertTaskEvent(task.id(), "WRITE", "WARN", "WRITER_FORMAT_REPAIR", 0);
                continue;
            }
            if (attempt > 0) {
                warnings.add("章节「" + chapter + "」输出格式异常，已自动修正一次");
                db.insertTaskEvent(task.id(), "WRITE", "OK", "WRITER_FORMAT_REPAIRED", 0);
            }
            return new WriterOutput(normalizeTopics(sanitize(parsed.html())), parsed.memory(),
                    parsed.citations(), parsed.practices(), inputTokens, outputTokens);
        }
        throw new IllegalStateException("Writer 格式修正循环异常");
    }

    private static final Pattern SECTION_TAG = Pattern.compile(
            "(?im)(?:^|\\n)\\s*<<<\\s*(CONTENT|MEMORY|CITATIONS|PRACTICES)\\s*>>>\\s*(?:\\n|$)");

    WriterOutput parseWriter(String content) {
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("模型输出为空");
        }
        String trimmed = stripOuterCodeFence(content.strip());
        Matcher tagMatcher = SECTION_TAG.matcher(trimmed);
        if (tagMatcher.find()) {
            return parseSectionedWriter(trimmed, tagMatcher);
        }
        return parseLegacyJsonWriter(trimmed);
    }

    private WriterOutput parseSectionedWriter(String text, Matcher firstMatch) {
        Map<String, String> sections = new LinkedHashMap<>();
        String currentTag = firstMatch.group(1).toUpperCase(Locale.ROOT);
        int contentStart = firstMatch.end();
        while (firstMatch.find()) {
            sections.put(currentTag, text.substring(contentStart, firstMatch.start()).strip());
            currentTag = firstMatch.group(1).toUpperCase(Locale.ROOT);
            contentStart = firstMatch.end();
        }
        sections.put(currentTag, text.substring(contentStart).strip());

        String rawContent = stripOuterCodeFence(sections.getOrDefault("CONTENT", ""));
        if (rawContent.isBlank()) {
            throw new IllegalStateException("模型返回的 CONTENT 段为空");
        }
        String html = MarkdownMathRenderer.toHtml(rawContent);
        if (html.isBlank()) {
            throw new IllegalStateException("模型返回的章节内容为空");
        }
        String memory = sections.getOrDefault("MEMORY", "").strip();
        if (memory.length() > 300) {
            memory = memory.substring(0, 300);
        }
        List<String> citations = parseCitationsSection(sections.get("CITATIONS"), html);
        List<WriterPractice> practices = parsePracticesSection(sections.get("PRACTICES"));
        return new WriterOutput(html, memory, citations, practices, 0, 0);
    }

    private WriterOutput parseLegacyJsonWriter(String content) {
        JsonNode node = com.examhelper.llm.SchemaValidator.parseObject(content);
        String html = MarkdownMathRenderer.toHtml(node.path("html").asText(""));
        String memory = node.path("memory").asText("");
        List<String> citations = new ArrayList<>();
        node.path("citations").forEach(n -> citations.add(n.asText()));
        if (html.isBlank()) {
            throw new IllegalStateException("模型返回的 html 为空");
        }
        if (memory.length() > 300) {
            memory = memory.substring(0, 300);
        }
        List<WriterPractice> practices = parsePracticesNode(node.path("practices"));
        return new WriterOutput(html, memory, citations, practices, 0, 0);
    }

    private static List<String> parseCitationsSection(String raw, String html) {
        List<String> citations = new ArrayList<>();
        if (raw != null && !raw.isBlank()) {
            String cleaned = stripOuterCodeFence(raw.strip());
            int first = cleaned.indexOf('[');
            int last = cleaned.lastIndexOf(']');
            if (first >= 0 && last > first) {
                try {
                    JsonNode arr = Json.MAPPER.readTree(cleaned.substring(first, last + 1));
                    if (arr.isArray()) {
                        arr.forEach(n -> {
                            String v = n.asText("").strip();
                            if (!v.isEmpty() && !citations.contains(v)) {
                                citations.add(v);
                            }
                        });
                        if (!citations.isEmpty()) {
                            return citations;
                        }
                    }
                } catch (Exception ignored) {
                    // 回退按 S 编号提取
                }
            }
            Matcher m = Pattern.compile("S\\d+").matcher(cleaned);
            while (m.find()) {
                String slot = m.group();
                if (!citations.contains(slot)) {
                    citations.add(slot);
                }
            }
            if (!citations.isEmpty()) {
                return citations;
            }
        }
        return new ArrayList<>(new LinkedHashSet<>(citedSlots(html)));
    }

    private static final Set<String> LATEX_BFNRT_COMMANDS = Set.of(
            "frac", "forall", "flat",
            "beta", "binom", "big", "Big", "bigg", "Bigg", "begin", "bar", "bmod", "bot",
            "bullet", "boxed", "bf",
            "theta", "Theta", "tau", "times", "text", "textbf", "textit", "mathrm", "to",
            "tan", "tanh", "triangle", "tilde", "top", "therefore",
            "rho", "rightarrow", "Rightarrow", "right", "rceil", "rfloor", "rm",
            "nu", "nabla", "neq", "ne", "not", "ni", "notin", "natural", "nmid", "norm",
            "newline");

    /** 修复 JSON 字符串内误写的 LaTeX 单反斜杠（如 \(、\frac、\theta），避免解析报错或被当成控制字符。 */
    static String repairJsonLatexBackslashes(String json) {
        if (json == null || json.isEmpty()) {
            return json == null ? "" : json;
        }
        StringBuilder out = new StringBuilder(json.length() + 16);
        boolean inString = false;
        int n = json.length();
        for (int i = 0; i < n; ) {
            char c = json.charAt(i);
            if (!inString) {
                if (c == '"') {
                    inString = true;
                }
                out.append(c);
                i++;
                continue;
            }
            if (c == '"') {
                inString = false;
                out.append(c);
                i++;
                continue;
            }
            if (c != '\\') {
                out.append(c);
                i++;
                continue;
            }
            if (i + 1 >= n) {
                out.append("\\\\");
                i++;
                continue;
            }
            char next = json.charAt(i + 1);
            if (next == '\\' || next == '"' || next == '/') {
                out.append('\\').append(next);
                i += 2;
                continue;
            }
            if (next == 'u' && i + 5 < n && isHex4(json, i + 2)) {
                out.append(json, i, i + 6);
                i += 6;
                continue;
            }
            if (next == 'b' || next == 'f' || next == 'n' || next == 'r' || next == 't') {
                String word = readLetters(json, i + 1);
                if (LATEX_BFNRT_COMMANDS.contains(word)) {
                    out.append("\\\\");
                    i++;
                } else {
                    out.append('\\').append(next);
                    i += 2;
                }
                continue;
            }
            out.append("\\\\");
            i++;
        }
        return out.toString();
    }

    private static boolean isHex4(String s, int start) {
        for (int j = 0; j < 4; j++) {
            char ch = s.charAt(start + j);
            boolean hex = (ch >= '0' && ch <= '9')
                    || (ch >= 'a' && ch <= 'f')
                    || (ch >= 'A' && ch <= 'F');
            if (!hex) {
                return false;
            }
        }
        return true;
    }

    private static String readLetters(String s, int start) {
        int end = start;
        while (end < s.length() && Character.isLetter(s.charAt(end))) {
            end++;
        }
        return s.substring(start, end);
    }

    private static List<WriterPractice> parsePracticesSection(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        String cleaned = stripOuterCodeFence(raw.strip());
        int first = cleaned.indexOf('[');
        int last = cleaned.lastIndexOf(']');
        if (first < 0 || last <= first) {
            throw new IllegalArgumentException("PRACTICES 段不是有效的 JSON 数组");
        }
        try {
            String repaired = repairJsonLatexBackslashes(cleaned.substring(first, last + 1));
            JsonNode arr = Json.MAPPER.readTree(repaired);
            if (!arr.isArray()) {
                throw new IllegalArgumentException("PRACTICES 段必须为 JSON 数组");
            }
            return parsePracticesNode(arr);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("PRACTICES JSON 解析失败", e);
        }
    }

    private static List<WriterPractice> parsePracticesNode(JsonNode arrayNode) {
        List<WriterPractice> practices = new ArrayList<>();
        if (arrayNode != null && arrayNode.isArray()) {
            for (JsonNode item : arrayNode) {
                practices.add(new WriterPractice(
                        item.path("stem").asText(""),
                        item.path("answer").asText(""),
                        item.path("analysis").asText(""),
                        com.examhelper.model.DomainEnums.PracticeSourceKind.valueOf(
                                item.path("sourceKind").asText("SELF").strip().toUpperCase(Locale.ROOT)),
                        parseNullableEnum(item, "bankCategory",
                                com.examhelper.model.DomainEnums.BankCategory.class),
                        parseNullableEnum(item, "processing",
                                com.examhelper.model.DomainEnums.PracticeProcessing.class),
                        com.examhelper.model.DomainEnums.AnswerOrigin.valueOf(
                                item.path("answerOrigin").asText("MODEL_DERIVED")
                                        .strip().toUpperCase(Locale.ROOT)),
                        stringList(item.path("pSlots")), stringList(item.path("sSlots")),
                        item.path("identityText").asText("")));
            }
        }
        return practices;
    }

    private static <E extends Enum<E>> E parseNullableEnum(JsonNode node, String field,
                                                           Class<E> enumType) {
        String value = node.path(field).asText("").strip();
        if (value.isEmpty() || "null".equalsIgnoreCase(value)) {
            return null;
        }
        return Enum.valueOf(enumType, value.toUpperCase(Locale.ROOT));
    }

    private static String stripOuterCodeFence(String text) {
        if (text == null) {
            return "";
        }
        String s = text.strip();
        if (s.startsWith("```")) {
            int firstNl = s.indexOf('\n');
            int lastFence = s.lastIndexOf("```");
            if (firstNl > 0 && lastFence > firstNl) {
                return s.substring(firstNl + 1, lastFence).strip();
            }
        }
        return s;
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
                                 Map<String, DocumentRow> docs, CitationMap citations,
                                 String language) {
        boolean english = "en".equalsIgnoreCase(language);
        StringBuilder html = new StringBuilder();
        html.append("<h2>").append(esc(chapter)).append("</h2>");
        html.append("<p class=\"chapter-lead\">")
                .append(english
                        ? "Compiled from " + chunks.size() + " grounded source excerpt(s); click citations to verify."
                        : "本章依据 " + chunks.size() + " 个材料片段整理，标注出处可回溯原文。")
                .append("</p>");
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
            html.append("\n<p>").append(badge(priority, english)).append("</p>");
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
        String memory = chapter + (english ? ": " : "：") + String.join(english ? "; " : "；",
                titles.subList(0, Math.min(3, titles.size())));
        if (memory.length() > 150) {
            memory = memory.substring(0, 150);
        }
        return new WriterOutput(html.toString(), memory, cited, 0, 0);
    }

    private static String badge(String priority, boolean english) {
        String cls = switch (priority) {
            case "必会" -> "must";
            case "常考" -> "often";
            case "查表定位" -> "lookup";
            default -> "know";
        };
        String label = english ? switch (priority) {
            case "必会" -> "Core";
            case "常考" -> "High-Freq";
            case "查表定位" -> "Ref";
            default -> "Context";
        } : priority;
        return "<span class=\"badge " + cls + "\">" + label + "</span>";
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

    /**
     * 统一产物契约：模型只被要求输出 h3 + badge，前端筛选依赖 .topic + data-priority。
     * 由程序为每个知识点补齐容器，离线样例与真实模型产物共用同一结构。
     */
    static String normalizeTopics(String html) {
        if (html == null || html.isBlank()) {
            return html == null ? "" : html;
        }
        String filled = fillTopicPriorities(html);
        if (!filled.contains("<h3")) {
            return filled;
        }
        Matcher matcher = H3_BLOCK.matcher(filled);
        List<int[]> covered = new ArrayList<>();
        Matcher topic = TOPIC_BLOCK.matcher(filled);
        while (topic.find()) {
            covered.add(new int[]{topic.start(), topic.end()});
        }
        StringBuilder out = new StringBuilder();
        int last = 0;
        boolean changed = false;
        while (matcher.find()) {
            if (inside(covered, matcher.start())) {
                continue;
            }
            String block = matcher.group(1) + matcher.group(2);
            if (TOPIC_CONTAINER.matcher(block).find()) {
                continue;
            }
            out.append(filled, last, matcher.start());
            out.append("<article class=\"topic\" data-priority=\"")
                    .append(priorityOf(block)).append("\">\n")
                    .append(matcher.group(1)).append(matcher.group(2))
                    .append("</article>\n");
            last = matcher.end();
            changed = true;
        }
        if (!changed) {
            return filled;
        }
        out.append(filled, last, filled.length());
        return out.toString();
    }

    /** 已有 topic 容器但缺 data-priority 或值非法时补齐；不能把「有容器」当成已规范化。 */
    private static String fillTopicPriorities(String html) {
        Matcher open = TOPIC_OPEN.matcher(html);
        List<Integer> starts = new ArrayList<>();
        List<Integer> ends = new ArrayList<>();
        List<String> tags = new ArrayList<>();
        while (open.find()) {
            starts.add(open.start());
            ends.add(open.end());
            tags.add(open.group(0));
        }
        if (starts.isEmpty()) {
            return html;
        }
        StringBuilder out = new StringBuilder();
        int last = 0;
        boolean changed = false;
        for (int i = 0; i < starts.size(); i++) {
            int start = starts.get(i);
            int end = ends.get(i);
            String tag = tags.get(i);
            int contentEnd = i + 1 < starts.size() ? starts.get(i + 1) : html.length();
            String priority = priorityOf(tag + html.substring(end, contentEnd));
            Matcher data = DATA_PRIORITY.matcher(tag);
            if (data.find()) {
                String value = data.group(2) != null ? data.group(2) : data.group(3);
                if (VALID_PRIORITIES.contains(value == null ? "" : value.strip())) {
                    continue;
                }
                out.append(html, last, start)
                        .append(tag, 0, data.start())
                        .append("data-priority=\"").append(priority).append("\"")
                        .append(tag.substring(data.end()));
                last = end;
                changed = true;
                continue;
            }
            int gt = tag.lastIndexOf('>');
            String head = tag.substring(0, gt);
            boolean selfClosing = head.endsWith("/");
            if (selfClosing) {
                head = head.substring(0, head.length() - 1);
            }
            out.append(html, last, start).append(head)
                    .append(" data-priority=\"").append(priority).append("\"")
                    .append(selfClosing ? "/>" : ">");
            last = end;
            changed = true;
        }
        if (!changed) {
            return html;
        }
        out.append(html, last, html.length());
        return out.toString();
    }

    private static boolean inside(List<int[]> ranges, int index) {
        for (int[] range : ranges) {
            if (index >= range[0] && index < range[1]) {
                return true;
            }
        }
        return false;
    }

    private static String priorityOf(String block) {
        Matcher badge = BADGE_CLASS.matcher(block);
        if (badge.find()) {
            String code = badge.group(2) != null ? badge.group(2) : badge.group(3);
            return switch (code.toLowerCase(Locale.ROOT)) {
                case "must" -> "必会";
                case "often" -> "常考";
                case "lookup" -> "查表定位";
                default -> "了解";
            };
        }
        for (String priority : List.of("必会", "常考", "查表定位", "了解")) {
            if (block.contains(priority)) {
                return priority;
            }
        }
        if (block.contains("[Core]")) {
            return "必会";
        }
        if (block.contains("[High-Freq]")) {
            return "常考";
        }
        if (block.contains("[Ref]")) {
            return "查表定位";
        }
        if (block.contains("[Context]")) {
            return "了解";
        }
        return "了解";
    }

    static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;");
    }
}
