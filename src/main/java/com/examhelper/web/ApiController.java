package com.examhelper.web;

import com.examhelper.agent.GenerateService;
import com.examhelper.agent.KnowledgeMap;
import com.examhelper.billing.TokenMeter;
import com.examhelper.model.DomainEnums.ControlResult;
import com.examhelper.model.DomainEnums.StopReason;
import com.examhelper.config.ExamHelperProperties;

import com.examhelper.index.ExamBlueprintBuilder;
import com.examhelper.index.DocumentRoleService;
import com.examhelper.index.IndexService;
import com.examhelper.index.KnowledgeMapBuilder;
import com.examhelper.ingest.CourseContentGuard;
import com.examhelper.ingest.DocumentRetryService;
import com.examhelper.ingest.ImportSourceStorage;
import com.examhelper.ingest.IngestService;
import com.examhelper.ingest.UploadStorage;
import com.examhelper.llm.LlmClient;
import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.Course;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.KnowledgeMapRow;
import com.examhelper.model.Models.SectionRow;
import com.examhelper.model.Models.TaskRow;
import com.examhelper.model.Models.UserRow;
import com.examhelper.store.Db;
import com.examhelper.util.Json;
import com.examhelper.web.dto.DocumentRetryResponse;
import com.examhelper.web.dto.DocumentView;
import com.examhelper.web.dto.IndexStartResponse;
import com.examhelper.web.dto.IndexStatusResponse;
import com.examhelper.web.dto.TaskCancelResponse;
import com.examhelper.write.MemoryCompressor;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api")
public class ApiController {

    private final Db db;
    private final IngestService ingest;
    private final GenerateService generate;
    private final LlmClient llm;
    private final ExamHelperProperties props;

    private final IndexService indexService;
    private final KnowledgeMapBuilder mapBuilder;
    private final ExamBlueprintBuilder blueprintBuilder;
    private final TokenMeter tokenMeter;
    private final CurrentUser currentUser;
    private final com.examhelper.billing.StopReasonArbiter stopArbiter;
    private final com.examhelper.billing.QuotaService quotaService;
    private final CourseContentGuard contentGuard;
    private final UploadStorage uploadStorage;
    private final DocumentRetryService documentRetry;
    private final ImportSourceStorage sourceStorage;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DocumentRoleService documentRoleService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.examhelper.practice.PracticeRepository practiceRepository;

    public ApiController(Db db, IngestService ingest, GenerateService generate,
                         LlmClient llm, ExamHelperProperties props,
                         IndexService indexService, KnowledgeMapBuilder mapBuilder,
                         ExamBlueprintBuilder blueprintBuilder, TokenMeter tokenMeter,
                         CurrentUser currentUser,
                         com.examhelper.billing.StopReasonArbiter stopArbiter,
                         CourseContentGuard contentGuard, UploadStorage uploadStorage,
                         DocumentRetryService documentRetry, ImportSourceStorage sourceStorage,
                         com.examhelper.billing.QuotaService quotaService) {
        this.tokenMeter = tokenMeter;
        this.db = db;
        this.ingest = ingest;
        this.generate = generate;
        this.llm = llm;
        this.props = props;
        this.indexService = indexService;
        this.quotaService = quotaService;
        this.mapBuilder = mapBuilder;
        this.blueprintBuilder = blueprintBuilder;
        this.currentUser = currentUser;
        this.stopArbiter = stopArbiter;
        this.contentGuard = contentGuard;
        this.uploadStorage = uploadStorage;
        this.documentRetry = documentRetry;
        this.sourceStorage = sourceStorage;
    }

    // ---------------- 基础 ----------------

    @GetMapping("/health")
    public Map<String, Object> health() {
        // 进程健康与模型配置分开：缺 Key 不影响登录/上传，索引与生成各自返回 503。
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("status", "ok");
        resp.put("llmAvailable", llm.available());
        resp.put("mode", llm.available() ? "llm" : "offline");
        resp.put("modelPro", props.llm().modelPro());
        resp.put("modelFlash", props.llm().modelFlash());
        resp.put("indexBatchSize", props.index().batchSize());
        resp.put("indexConcurrency", indexService.indexConcurrency());
        resp.put("activeIndexCount", indexService.activeIndexCount());
        resp.put("indexQueueCount", indexService.indexQueueCount());

        resp.put("reviewMaxRewrite", props.review().maxRewrite());
        resp.put("quotaEnabled", props.quota().enabled());
        com.examhelper.billing.QuotaService.ServerSnapshot server = quotaService.serverSnapshot();
        resp.put("serverQuota", Map.of(
                "dailyLimit", server.dailyLimit(),
                "used", server.used(),
                "remaining", server.remaining(),
                "date", server.usageDate()));
        resp.put("authEnabled", authEnabled());
        return resp;
    }

    /** 演示用：列出允许导入的服务器目录及其一级子目录（仅管理员）。 */
    @GetMapping("/import-roots")
    public Map<String, Object> importRoots() {
        requireAdmin();
        List<Map<String, Object>> roots = new ArrayList<>();
        for (Path root : ingest.importRoots()) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("path", root.toString());
            item.put("name", root.getFileName() == null ? root.toString() : root.getFileName().toString());
            List<Map<String, String>> children = new ArrayList<>();
            try (var stream = Files.list(root)) {
                stream.filter(Files::isDirectory)
                        .filter(p -> !p.getFileName().toString().startsWith("."))
                        .sorted()
                        .limit(60)
                        .forEach(p -> children.add(Map.of(
                                "name", p.getFileName().toString(),
                                "path", p.toString())));
            } catch (IOException ignored) {
                // 目录不可读时返回空列表
            }
            item.put("children", children);
            roots.add(item);
        }
        return Map.of("roots", roots);
    }

    // ---------------- 课程 ----------------

    @GetMapping("/courses")
    public List<Map<String, Object>> courses() {
        List<Course> source = authEnabled() && !currentUser.isAdmin()
                ? db.listCoursesByOwner(currentUser.id())
                : db.listCourses();
        List<Map<String, Object>> list = new ArrayList<>();
        for (Course c : source) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("course", c);
            item.put("documentCount", db.listDocuments(c.id()).size());
            item.put("chunkCount", db.listChunks(c.id()).size());
            item.put("baselineTokens", db.baselineTokens(c.id()));
            item.put("taskCount", db.listTasks(c.id()).size());
            list.add(item);
        }
        return list;
    }

    @PostMapping("/courses")
    public Course createCourse(@RequestBody Map<String, String> body) {
        String name = body.getOrDefault("name", "").strip();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("课程名称不能为空");
        }
        String type = body.getOrDefault("type", "HARD").toUpperCase(Locale.ROOT);
        if (!List.of("HARD", "PASS", "LOOKUP", "HUMANITIES").contains(type)) {
            throw new IllegalArgumentException("课程类型必须是 HARD / PASS / LOOKUP / HUMANITIES");
        }
        Course course = new Course(Json.id(), name, type, System.currentTimeMillis());
        db.insertCourse(course, authEnabled() ? currentUser.id() : null);
        return course;
    }

    @DeleteMapping("/courses/{id}")
    public Map<String, Object> deleteCourse(@PathVariable String id) {
        List<String> uploadIds;
        List<String> sourceKeys;
        List<TaskRow> tasks;
        synchronized (db) {
            requireCourseOwner(id);
            contentGuard.assertStable(id);
            tasks = db.listTasks(id);
            if (tasks.stream().anyMatch(t -> generate.isExecuting(t.id()) || !Db.terminalTask(t.status()))) {
                throw ApiException.conflict("COURSE_BUSY", "课程仍有生成任务，请先停止任务并等待结束后再删除");
            }
            if (!db.querySql("SELECT 1 FROM upload_session WHERE course_id=? AND status='MERGING' LIMIT 1",
                    rs -> 1, id).isEmpty()) {
                throw ApiException.conflict("COURSE_BUSY", "资料正在合并，请稍后再删除课程");
            }
            uploadIds = db.listUploadSessionIds(id);
            sourceKeys = db.listRetrySourceKeys(id);
            db.deleteCourse(id);
        }
        // 文件清理放在 DB 锁外，避免大目录清理阻塞其他用户；与分片写入共用会话锁。
        uploadIds.forEach(uploadId -> {
            synchronized (uploadStorage.lockOf(uploadId)) { uploadStorage.deleteSessionFiles(uploadId); }
        });
        sourceStorage.deleteAll(sourceKeys);
        tasks.forEach(t -> deleteTaskOutput(t.id()));
        return Map.of("deleted", true);
    }

    @DeleteMapping("/tasks/{id}")
    public Map<String, Object> deleteTask(@PathVariable String id) {
        synchronized (db) {
            requireTaskOwner(id);
            if (generate.isExecuting(id)) {
                throw ApiException.conflict("TASK_RUNNING", "请先停止任务并等待结束后再删除");
            }
            db.deleteTask(id);
        }
        deleteTaskOutput(id);
        return Map.of("deleted", true);
    }

    private void deleteTaskOutput(String taskId) {
        // 只删除服务端规定的输出路径，不使用客户端输入或数据库中的任意路径。
        Path outputDir = Path.of(props.dataDir(), "output").toAbsolutePath().normalize();
        Path output = outputDir.resolve(taskId + ".html").normalize();
        if (!output.startsWith(outputDir) || !output.getParent().equals(outputDir)) return;
        try {
            Files.deleteIfExists(output);
        } catch (IOException e) {
            org.slf4j.LoggerFactory.getLogger(ApiController.class)
                    .warn("历史任务已删除，但输出文件清理失败 task={}", taskId, e);
        }
    }

    @GetMapping("/courses/{id}/documents")
    public List<DocumentView> documents(@PathVariable String id) {
        requireCourse(id);
        List<DocumentView> views = new ArrayList<>();
        for (DocumentRow doc : db.listDocuments(id)) {
            views.add(documentRetry.view(doc));
        }
        return views;
    }

    @GetMapping("/courses/{id}/documents/{docId}")
    public DocumentView document(@PathVariable String id, @PathVariable String docId) {
        requireCourse(id);
        DocumentRow doc = db.getDocument(docId);
        if (doc == null || !id.equals(doc.courseId())) {
            throw ApiException.notFound("资料不存在");
        }
        return documentRetry.view(doc);
    }

    @PostMapping("/courses/{id}/documents/{docId}/retry")
    public DocumentRetryResponse retryDocument(
            @PathVariable String id, @PathVariable String docId,
            @RequestHeader(value = "Idempotency-Key", required = false) String requestKey) {
        requireCourseOwner(id);
        return documentRetry.retry(id, docId, requestKey);
    }

    @GetMapping("/courses/{id}/import-status")
    public IngestService.ImportState importStatus(@PathVariable String id) {
        requireCourse(id);
        return ingest.stateOf(id);
    }

    @PostMapping("/courses/{id}/import")
    public Map<String, Object> importDirectory(@PathVariable String id,
                                               @RequestBody Map<String, String> body) {
        requireCourse(id);
        requireAdmin();
        String path = body.getOrDefault("path", "").strip();
        if (path.isEmpty()) {
            throw new IllegalArgumentException("缺少目录路径");
        }
        ingest.importDirectoryAsync(id, path);
        return Map.of("started", true, "path", path);
    }

    @PostMapping("/courses/{id}/upload")
    public Map<String, Object> uploadZip(@PathVariable String id,
                                         @RequestPart("file") MultipartFile file) throws Exception {
        requireCourse(id);
        String name = file.getOriginalFilename() == null ? "" : file.getOriginalFilename();
        if (!name.toLowerCase(Locale.ROOT).endsWith(".zip")) {
            throw new IllegalArgumentException("目前上传接口只接受 zip 压缩包");
        }
        contentGuard.assertStable(id);
        ingest.importZipAsync(id, file);
        return Map.of("started", true, "fileName", name);
    }

    @GetMapping("/courses/{id}/map")
    public List<Map<String, Object>> knowledgeMap(@PathVariable String id) {
        requireCourse(id);
        List<DocumentRow> docs = db.listDocuments(id);
        List<ChunkRow> chunks = db.listChunks(id);
        List<Map<String, Object>> result = new ArrayList<>();
        for (KnowledgeMap.Chapter chapter : KnowledgeMap.build(docs, chunks)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", chapter.name());
            item.put("documents", chapter.documents().size());
            item.put("chunks", chapter.chunks().size());
            item.put("estTokens", chapter.estTokens());
            item.put("files", chapter.documents().stream().map(DocumentRow::relPath).toList());
            result.add(item);
        }
        return result;
    }

    @GetMapping("/courses/{id}/stats")
    public Map<String, Object> courseStats(@PathVariable String id) {
        requireCourse(id);
        List<DocumentRow> docs = db.listDocuments(id);
        Map<String, Integer> byStatus = new LinkedHashMap<>();
        docs.forEach(d -> byStatus.merge(d.status(), 1, Integer::sum));
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("documents", docs.size());
        stats.put("byStatus", byStatus);
        stats.put("chunks", db.listChunks(id).size());
        stats.put("baselineTokens", db.baselineTokens(id));
        stats.put("rawBaselineTokens", db.rawBaselineTokens(id));
        int rawChars = docs.stream().mapToInt(DocumentRow::rawChars).sum();
        int cleanChars = docs.stream().mapToInt(DocumentRow::cleanChars).sum();
        stats.put("rawChars", rawChars);
        stats.put("cleanChars", cleanChars);
        stats.put("headerFooterLines", docs.stream().mapToInt(DocumentRow::headerFooterLines).sum());
        stats.put("duplicatePages", docs.stream().mapToInt(DocumentRow::duplicatePages).sum());
        stats.put("lowTextPages", docs.stream().mapToInt(DocumentRow::lowTextPages).sum());
        stats.put("cleanRate", rawChars == 0 ? 0.0
                : Math.round(cleanChars * 10000.0 / rawChars) / 10000.0);
        stats.put("questionUnits", generate.availableBankQuestionCount(id));
        return stats;
    }

    @GetMapping("/courses/{id}/search")
    public List<ChunkRow> search(@PathVariable String id, @RequestParam String q) {
        requireCourse(id);
        return db.search(id, q, 20);
    }

    // ---------------- 索引与知识地图 ----------------

    @PostMapping("/courses/{id}/index")
    public IndexStartResponse index(@PathVariable String id) {
        requireCourse(id);
        return indexService.start(id);
    }

    @GetMapping("/courses/{id}/index-status")
    public IndexStatusResponse indexStatus(@PathVariable String id) {
        requireCourse(id);
        return indexService.state(id);
    }

    @PostMapping("/courses/{id}/index/cancel")
    public IndexStatusResponse cancelIndex(@PathVariable String id) {
        requireCourseOwner(id);
        return indexService.stop(id);
    }

    @GetMapping("/courses/{id}/review-chapters")
    public List<Map<String, Object>> reviewChapters(@PathVariable String id) {
        requireCourse(id);
        return generate.reviewChapters(id);
    }

    @GetMapping("/courses/{id}/knowledge-map")
    public Map<String, Object> knowledgeMapTree(@PathVariable String id,
                                                @RequestParam(defaultValue = "latest") String version) {
        requireCourse(id);
        KnowledgeMapRow row = db.latestKnowledgeMap(id);
        if (row == null) {
            row = mapBuilder.build(id);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("version", row == null ? 0 : row.version());
        resp.put("source", row == null ? "RULE" : row.source());
        resp.put("chunkCount", row == null ? 0 : row.chunkCount());
        resp.put("estTokens", row == null ? 0 : row.estTokens());
        if (row != null) {
            try {
                resp.put("tree", Json.MAPPER.readTree(row.treeJson()));
            } catch (Exception e) {
                resp.put("tree", null);
            }
        }
        return resp;
    }

    @GetMapping("/courses/{id}/exam-blueprint")
    public Map<String, Object> examBlueprint(@PathVariable String id) {
        requireCourse(id);
        String json = db.getExamBlueprint(id);
        if (json == null || json.isBlank()) {
            json = blueprintBuilder.build(id);
        }
        try {
            return Json.MAPPER.readValue(json, Map.class);
        } catch (Exception e) {
            return Map.of("items", List.of());
        }
    }

    @PatchMapping("/courses/{id}/documents/{docId}")
    public DocumentView patchDocument(@PathVariable String id, @PathVariable String docId,
                                      @RequestBody Map<String, String> body) {
        requireCourseOwner(id);
        String role = body.getOrDefault("role", "").toUpperCase(Locale.ROOT);
        if (!List.of("LECTURE", "EXAM", "HOMEWORK", "OTHER").contains(role)) {
            throw new IllegalArgumentException("role 必须是 LECTURE / EXAM / HOMEWORK / OTHER");
        }
        if (documentRoleService == null) {
            db.updateDocumentRole(docId, role);
            return documentRetry.view(db.getDocument(docId));
        }
        DocumentRoleService.Result result = documentRoleService.updateRole(id, docId, role);
        DocumentView view = documentRetry.view(result.document());
        return DocumentView.withRebuild(view, result.rebuildRequired(), result.revision());
    }

    // ---------------- 任务 ----------------

    @PostMapping("/courses/{id}/tasks")
    public TaskRow createTask(@PathVariable String id,
                              @RequestBody(required = false) Map<String, Object> body) {
        requireCourse(id);
        return generate.createTask(id, requestOf(body), controlsOf(body));
    }

    @PostMapping("/courses/{id}/plan/preview")
    public Map<String, Object> previewPlan(@PathVariable String id,
                                           @RequestBody(required = false) Map<String, Object> body) {
        requireCourse(id);
        return generate.previewPlan(id, requestOf(body), controlsOf(body));
    }

    private static String requestOf(Map<String, Object> body) {
        Object raw = body == null ? null : body.get("request");
        String request = raw == null ? "" : String.valueOf(raw).strip();
        if (!request.isEmpty()) {
            return request;
        }
        Object lang = body == null ? null : body.get("language");
        if (lang instanceof String s && "en".equalsIgnoreCase(s.strip())) {
            return "Generate comprehensive study guide";
        }
        return "生成完整复习提纲";
    }

    private static com.examhelper.plan.PlanControls controlsOf(Map<String, Object> body) {
        if (body == null) {
            return com.examhelper.plan.PlanControls.NONE;
        }
        boolean explicit = body.containsKey("chapterNames") || body.containsKey("chapters");
        java.util.Set<String> names = null;
        if (body.containsKey("chapterNames")) {
            if (!(body.get("chapterNames") instanceof java.util.List<?> list)) {
                throw new ApiException(400, "INVALID_CHAPTER_SELECTION", "chapterNames 必须是章节名数组");
            }
            names = new java.util.LinkedHashSet<>();
            for (Object item : list) {
                if (!(item instanceof String text) || text.isBlank()) {
                    throw new ApiException(400, "INVALID_CHAPTER_SELECTION", "章节名必须是非空字符串");
                }
                names.add(text.strip());
            }
        }
        java.util.Set<Integer> chapters = null;
        if (body.containsKey("chapters")) {
            if (!(body.get("chapters") instanceof java.util.List<?> list)) {
                throw new ApiException(400, "INVALID_CHAPTER_SELECTION", "chapters 必须是章号数组");
            }
            chapters = new java.util.LinkedHashSet<>();
            for (Object item : list) {
                int value = strictInt(item, "INVALID_CHAPTER_SELECTION", "章号必须是整数");
                if (value <= 0) {
                    throw new ApiException(400, "INVALID_CHAPTER_SELECTION", "章号必须是正整数");
                }
                chapters.add(value);
            }
        }
        String depth = body.get("depth") instanceof String text && !text.isBlank()
                ? text.strip() : null;
        Integer practiceTotal = null;
        if (body.containsKey("practiceTotal") && body.get("practiceTotal") != null) {
            practiceTotal = strictInt(body.get("practiceTotal"), "INVALID_PRACTICE_COUNT", "题量必须是整数");
            if (practiceTotal < 0) {
                throw new ApiException(400, "INVALID_PRACTICE_COUNT", "题量不能为负数");
            }
        }
        String language = null;
        if (body.containsKey("language") && body.get("language") != null) {
            if (!(body.get("language") instanceof String text)) {
                throw new ApiException(400, "INVALID_LANGUAGE", "language 必须是字符串（zh 或 en）");
            }
            String trimmed = text.strip().toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty()) {
                if (!"zh".equals(trimmed) && !"en".equals(trimmed)) {
                    throw new ApiException(400, "INVALID_LANGUAGE", "输出语言仅支持 zh 或 en");
                }
                language = trimmed;
            }
        }
        return new com.examhelper.plan.PlanControls(chapters, names, depth, practiceTotal, explicit,
                language);
    }

    private static int strictInt(Object item, String code, String message) {
        if (item instanceof Integer value) {
            return value;
        }
        if (item instanceof Number number) {
            double value = number.doubleValue();
            if (value != Math.rint(value)) {
                throw new ApiException(400, code, message + "，不能是小数");
            }
            if (value > Integer.MAX_VALUE || value < Integer.MIN_VALUE) {
                throw new ApiException(400, code, message);
            }
            return (int) value;
        }
        if (item instanceof String text && text.strip().matches("-?\\d+")) {
            try {
                return Integer.parseInt(text.strip());
            } catch (NumberFormatException e) {
                throw new ApiException(400, code, message);
            }
        }
        throw new ApiException(400, code, message);
    }

    @GetMapping("/courses/{id}/tasks")
    public List<Map<String, Object>> tasks(@PathVariable String id) {
        requireCourse(id);
        List<Map<String, Object>> list = new ArrayList<>();
        for (TaskRow t : db.listTasks(id)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("task", t);
            item.put("tokens", db.totalTokens(t.id()));
            item.put("sections", db.listSections(t.id()).size());
            list.add(item);
        }
        return list;
    }

    @PostMapping("/tasks/{id}/cancel")
    public TaskCancelResponse cancelTask(@PathVariable String id) {
        requireTaskOwner(id);
        ControlResult result = stopArbiter.requestTaskStop(id, StopReason.USER_STOPPED);
        TaskRow task = db.getTask(id);
        if (task != null && "PARTIAL".equals(task.status())) {
            generate.cancelQueued(id);
        }
        StopReason stopReason = null;
        if (task != null && "PARTIAL".equals(task.status())
                && task.stopReason() != null && !task.stopReason().isBlank()) {
            stopReason = StopReason.valueOf(task.stopReason());
        }
        return new TaskCancelResponse(id, result == ControlResult.ACCEPTED, result,
                task == null ? null : task.status(), stopReason,
                task == null ? null : task.error(), cancelMessage(result, task));
    }

    @PostMapping("/tasks/{id}/retry")
    public TaskRow retryTask(@PathVariable String id) {
        synchronized (db) {
            requireTaskOwner(id);
            TaskRow task = db.getTask(id);
            contentGuard.assertStable(task.courseId());
            return generate.retryTask(id);
        }
    }

    /** 不阻塞到章节结束：只回写首个候选与当前真实状态。 */
    private static String cancelMessage(ControlResult result, TaskRow task) {
        return switch (result) {
            case ACCEPTED -> task != null && "PARTIAL".equals(task.status())
                    ? "排队中的任务已取消"
                    : "已受理停止请求，将在当前章节完成后停止";
            case ALREADY_REQUESTED -> "停止请求已受理，等待当前章节完成";
            case ALREADY_PARTIAL -> "任务已部分完成，无需重复取消";
            case ALREADY_DONE -> "任务已完成，无需取消";
            case NOT_RUNNING -> task != null && "FAILED".equals(task.status())
                    ? (task.error() == null || task.error().isBlank() ? "任务已失败" : task.error())
                    : "任务未在运行，无需取消";
        };
    }

    @GetMapping("/tasks/{id}")
    public Map<String, Object> task(@PathVariable String id) {
        TaskRow task = requireTask(id);
        List<SectionRow> sections = db.listSections(id);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("task", task);
        resp.put("sections", sections.stream().map(s -> Map.of(
                "idx", s.idx(),
                "chapter", s.chapter(),
                "inputTokens", s.inputTokens(),
                "outputTokens", s.outputTokens(),
                "memory", MemoryCompressor.repairDisplayMemory(s.chapter(), s.html(), s.memory())
        )).toList());
        resp.put("traces", db.listTraces(id));
        resp.put("tokens", db.totalTokens(id));
        resp.put("baselineTokens", task.baselineTokens());
        // 刷新后重建停止中间态；pending 候选保持内部，不进入接口。
        Db.TaskControlState control = db.taskControlState(id);
        resp.put("cancelRequested", control != null && control.cancelRequested());
        resp.put("cancelRequestedAt", control == null ? null : control.cancelRequestedAt());
        resp.put("rawBaselineTokens", db.rawBaselineTokens(task.courseId()));
        resp.put("runningChapterIndices", generate.runningChapterIndices(id));
        resp.put("chapterConcurrency", props.write() == null
                ? 1 : Math.max(1, props.write().chapterConcurrency()));
        if (practiceRepository != null) {
            resp.put("practices", practiceRepository.listPractices(id).stream()
                    .map(item -> Map.of(
                            "practiceId", item.practiceId(),
                            "chapterKey", item.chapterKey(),
                            "stem", item.practice().stem(),
                            "sourceKind", item.practice().sourceKind().name(),
                            "bankCategory", item.practice().bankCategory() == null
                                    ? "" : item.practice().bankCategory().name(),
                            "processing", item.practice().processing() == null
                                    ? "" : item.practice().processing().name(),
                            "answerOrigin", item.practice().answerOrigin().name(),
                            "reused", item.reused(),
                            "firstChapter", item.firstChapter() == null
                                    ? "" : item.firstChapter()))
                    .toList());
            resp.put("practiceWarnings", db.querySql(
                    "SELECT message FROM review_finding WHERE task_id=? "
                            + "AND rule IN ('PRACTICE_COUNT_MISMATCH','FABRICATED_BANK_SOURCE',"
                            + "'INVALID_P_CITATION') AND resolved=0 ORDER BY created_at",
                    rs -> rs.getString(1), id));
        }
        String planJson = db.getTaskPlan(id);
        if (planJson != null && !planJson.isBlank()) {
            try {
                JsonNode plan = Json.MAPPER.readTree(planJson);
                resp.put("plan", plan);
                resp.put("warnings", plan.path("warnings"));
                resp.put("mode", plan.path("mode").asText("offline"));
            } catch (Exception ignored) {
                resp.put("plan", null);
            }
        }
        return resp;
    }

    @GetMapping("/chunks/{id}")
    public Map<String, Object> chunk(@PathVariable String id) {
        ChunkRow chunk = db.getChunk(id);
        if (chunk == null) {
            throw ApiException.notFound("片段不存在");
        }
        requireCourse(chunk.courseId());
        DocumentRow doc = db.getDocument(chunk.documentId());
        com.examhelper.ingest.CitationTextCleaner.Cleaned cleaned =
                com.examhelper.ingest.CitationTextCleaner.formatForDisplay(chunk.text());
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("chunk", chunk);
        resp.put("document", doc);
        resp.put("displayText", cleaned.text());
        resp.put("hasFormulaGap", cleaned.hasFormulaGap());
        resp.put("knowledgePoints", db.chunkKnowledgePoints(chunk.id()));
        return resp;
    }

    @GetMapping("/question-units/{unitId}")
    public com.examhelper.web.dto.QuestionUnitView questionUnit(@PathVariable String unitId) {
        if (practiceRepository == null) {
            throw ApiException.notFound("题目单元不存在");
        }
        com.examhelper.model.Models.QuestionUnit unit = practiceRepository.getUnit(unitId);
        if (unit == null) {
            throw ApiException.notFound("题目单元不存在");
        }
        requireCourse(unit.courseId());
        DocumentRow document = db.getDocument(unit.documentId());
        return new com.examhelper.web.dto.QuestionUnitView(unit.unitId(), unit.familyId(),
                unit.sourceRole(), unit.fullText(), unit.answerText(), unit.analysisText(),
                unit.locations(), document == null ? "" : document.relPath());
    }

    @GetMapping("/tasks/{id}/tokens")
    public Map<String, Object> taskTokens(@PathVariable String id,
                                          @RequestParam(defaultValue = "CLEAN") String basis) {
        requireTask(id);
        return tokenMeter.taskTokens(id, basis);
    }

    @GetMapping("/courses/{id}/dashboard")
    public Map<String, Object> dashboard(@PathVariable String id,
                                         @RequestParam(defaultValue = "CLEAN") String basis) {
        requireCourse(id);
        return tokenMeter.dashboard(id, basis);
    }

    @GetMapping("/tasks/{id}/review")
    public Map<String, Object> review(@PathVariable String id) {
        requireTask(id);
        List<Map<String, Object>> findings = new ArrayList<>();
        List<String> legacyWarnings = new ArrayList<>();
        int fatal = 0;
        int warning = 0;
        List<com.examhelper.model.Models.ReviewFindingRow> rows = db.listReviewFindings(id);
        if (rows.isEmpty()) {
            // 旧任务没有落表，按 plan_json.warnings 投影，保持字段兼容
            for (String message : planWarnings(id)) {
                String rule = message.contains("不存在") ? "R2" : "R1";
                boolean isFatal = "R2".equals(rule);
                Map<String, Object> finding = new LinkedHashMap<>();
                finding.put("id", null);
                finding.put("chapter", null);
                finding.put("rule", rule);
                finding.put("severity", isFatal ? "FATAL" : "WARNING");
                finding.put("slot", null);
                finding.put("message", message);
                finding.put("source", "RULE");
                finding.put("resolved", 0);
                findings.add(finding);
                legacyWarnings.add(message);
                if (isFatal) {
                    fatal++;
                } else {
                    warning++;
                }
            }
        } else {
            for (com.examhelper.model.Models.ReviewFindingRow row : rows) {
                Map<String, Object> finding = new LinkedHashMap<>();
                finding.put("id", row.id());
                finding.put("chapter", row.chapter());
                finding.put("rule", row.rule());
                finding.put("severity", row.severity());
                finding.put("slot", row.slot());
                finding.put("message", row.message());
                finding.put("source", row.source());
                finding.put("resolved", row.resolved() ? 1 : 0);
                findings.add(finding);
                legacyWarnings.add(row.message());
                if (!row.resolved()) {
                    if ("FATAL".equals(row.severity())) {
                        fatal++;
                    } else {
                        warning++;
                    }
                }
            }
        }
        boolean llmReviewed = db.listTaskEvents(id).stream()
                .anyMatch(e -> "LLM_REVIEWED".equals(e.message()));
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("fatal", fatal);
        summary.put("warning", warning);
        summary.put("rewritten", db.getTaskRewriteCount(id));
        summary.put("llmReviewed", llmReviewed);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("summary", summary);
        resp.put("findings", findings);
        resp.put("warnings", legacyWarnings);
        return resp;
    }

    @GetMapping("/tasks/{id}/guide")
    public ResponseEntity<Resource> guide(@PathVariable String id) {
        TaskRow task = requireTask(id);
        if (task.outputPath() == null) {
            throw new IllegalArgumentException("指南尚未生成完成");
        }
        Path path = Path.of(task.outputPath());
        if (!Files.exists(path)) {
            throw new IllegalArgumentException("指南文件不存在");
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_HTML_VALUE + ";charset=UTF-8")
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"guide.html\"")
                .body(new FileSystemResource(path));
    }

    private List<String> planWarnings(String taskId) {
        List<String> warnings = new ArrayList<>();
        String planJson = db.getTaskPlan(taskId);
        if (planJson == null || planJson.isBlank()) {
            return warnings;
        }
        try {
            JsonNode node = Json.MAPPER.readTree(planJson).path("warnings");
            for (JsonNode w : node) {
                warnings.add(w.asText());
            }
        } catch (Exception ignored) {
            // 计划损坏时返回空结果
        }
        return warnings;
    }

    private boolean authEnabled() {
        return props.auth() != null && props.auth().enabled();
    }

    private void requireAdmin() {
        if (authEnabled() && !currentUser.isAdmin()) {
            throw ApiException.forbidden("FORBIDDEN", "需要管理员权限");
        }
    }

    private Course requireCourse(String id) {
        Course course = db.getCourse(id);
        if (course == null) {
            throw ApiException.notFound("课程不存在");
        }
        if (!authEnabled()) {
            return course;
        }
        UserRow user = currentUser.get();
        if (user == null) {
            throw ApiException.unauthorized("UNAUTHENTICATED", "未登录或会话已失效");
        }
        if ("ADMIN".equals(user.role())) {
            return course;
        }
        String owner = db.getCourseOwner(id);
        if (owner == null || !owner.equals(user.id())) {
            // 越权与不存在返回同一结果，避免枚举
            throw ApiException.notFound("课程不存在");
        }
        return course;
    }

    /** 停止类写操作只允许课程所有者；管理员与其他用户统一 404。 */
    private void requireCourseOwner(String id) {
        requireCourse(id);
        if (!authEnabled()) {
            return;
        }
        UserRow user = currentUser.get();
        if (user == null || "ADMIN".equals(user.role())) {
            throw ApiException.notFound("课程不存在");
        }
        String owner = db.getCourseOwner(id);
        if (owner == null || !owner.equals(user.id())) {
            throw ApiException.notFound("课程不存在");
        }
    }

    private TaskRow requireTask(String id) {
        TaskRow task = db.getTask(id);
        if (task == null) {
            throw ApiException.notFound("任务不存在");
        }
        requireCourse(task.courseId());
        return task;
    }

    /** 任务停止/续跑/删除只允许所有者；管理员与其他用户统一 404。 */
    private void requireTaskOwner(String id) {
        requireTask(id);
        if (!authEnabled()) {
            return;
        }
        UserRow user = currentUser.get();
        if (user == null || "ADMIN".equals(user.role())) {
            throw ApiException.notFound("任务不存在");
        }
        String owner = db.getTaskOwner(id);
        if (owner == null || !owner.equals(user.id())) {
            throw ApiException.notFound("任务不存在");
        }
    }
}
