package com.examhelper.demo;

import com.examhelper.agent.GenerateService.PlanChapter;
import com.examhelper.agent.GuideAssembler;
import com.examhelper.config.ExamHelperProperties;
import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.Course;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.SectionRow;
import com.examhelper.model.Models.TaskRow;
import com.examhelper.store.Db;
import com.examhelper.util.Json;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 新用户注册后自动克隆一份预置公开示例课程（零实时 LLM 调用、零 token 消耗、按用户彻底隔离）。
 */
@Service
public class DemoCourseProvisioner {

    private static final Logger log = LoggerFactory.getLogger(DemoCourseProvisioner.class);
    private static final String SNAPSHOT_RESOURCE = "/demo/sample-course-snapshot.json";

    public record ProvisionedDemo(String courseId, String taskId) {
    }

    private final Db db;
    private final GuideAssembler guideAssembler;
    private final ExamHelperProperties props;
    private final boolean enabled;
    private volatile JsonNode cachedSnapshot;
    private volatile boolean loadAttempted;

    public DemoCourseProvisioner(Db db, GuideAssembler guideAssembler,
                                 ExamHelperProperties props,
                                 @Value("${examhelper.demo.enabled:true}") boolean enabled) {
        this.db = db;
        this.guideAssembler = guideAssembler;
        this.props = props;
        this.enabled = enabled;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public Optional<ProvisionedDemo> provisionForUser(String userId) {
        if (!enabled || userId == null || userId.isBlank()) {
            return Optional.empty();
        }
        JsonNode snapshot = loadSnapshot();
        if (snapshot == null || snapshot.isMissingNode()) {
            return Optional.empty();
        }

        Map<String, String> idMap = buildIdMap(snapshot);
        long now = System.currentTimeMillis();

        JsonNode courseNode = snapshot.path("course");
        String oldCourseId = courseNode.path("id").asText();
        String newCourseId = idMap.get(oldCourseId);
        Course clonedCourse = new Course(
                newCourseId,
                courseNode.path("name").asText("概率论与数理统计（公开示例）"),
                courseNode.path("type").asText("HARD"),
                now
        );

        JsonNode taskNode = snapshot.path("task");
        String oldTaskId = taskNode.path("id").asText();
        String newTaskId = idMap.get(oldTaskId);
        long taskDuration = Math.max(1000L,
                taskNode.path("finished_at").asLong(0) - taskNode.path("created_at").asLong(0));
        long taskFinishedAt = now;
        long taskCreatedAt = now - taskDuration;

        Path outputDir = Path.of(props.dataDir(), "output").toAbsolutePath().normalize();
        Path outputPath = outputDir.resolve(newTaskId + ".html").normalize();
        if (!outputPath.startsWith(outputDir)) {
            throw new IllegalStateException("非法示例指南输出路径");
        }

        String remappedPlanJson = remapEmbeddedJson(textOrNull(taskNode, "plan_json"), idMap);
        TaskRow clonedTask = new TaskRow(
                newTaskId,
                newCourseId,
                taskNode.path("request").asText(""),
                "DONE",
                null,
                taskNode.path("baseline_tokens").asInt(0),
                outputPath.toString(),
                taskCreatedAt,
                taskFinishedAt,
                null,
                taskNode.path("depth").asText("deep"),
                taskNode.path("need_practice").asInt(1) != 0,
                textOrNull(taskNode, "scope_json"),
                taskNode.path("tokens_used").asInt(0),
                null,
                userId
        );

        Map<String, DocumentRow> docMap = new LinkedHashMap<>();
        List<SectionRow> clonedSections = new ArrayList<>();

        db.inTransaction(() -> {
            db.insertCourse(clonedCourse, userId);

            for (JsonNode d : snapshot.path("documents")) {
                String newDocId = idMap.get(d.path("id").asText());
                DocumentRow doc = new DocumentRow(
                        newDocId,
                        newCourseId,
                        d.path("rel_path").asText(),
                        textOrNull(d, "ext"),
                        textOrNull(d, "role"),
                        d.path("pages").asInt(0),
                        d.path("raw_chars").asInt(0),
                        d.path("clean_chars").asInt(0),
                        d.path("low_text_pages").asInt(0),
                        textOrNull(d, "skip_reason"),
                        textOrNull(d, "status"),
                        d.path("est_tokens").asInt(0),
                        d.path("header_footer_lines").asInt(0),
                        d.path("duplicate_pages").asInt(0)
                );
                db.insertDocument(doc, textOrNull(d, "sha256"));
                docMap.put(newDocId, doc);
            }

            for (JsonNode c : snapshot.path("chunks")) {
                String newChunkId = idMap.get(c.path("id").asText());
                String newDocId = idMap.get(c.path("document_id").asText());
                ChunkRow chunk = new ChunkRow(
                        newChunkId,
                        newDocId,
                        newCourseId,
                        c.path("seq").asInt(0),
                        c.path("loc_start").asInt(0),
                        c.path("loc_end").asInt(0),
                        c.path("loc_kind").asText("PAGE"),
                        textOrNull(c, "heading_path"),
                        c.path("text").asText(""),
                        c.path("est_tokens").asInt(0),
                        textOrNull(c, "summary"),
                        c.path("priority").asText("了解")
                );
                db.insertChunk(chunk);
            }

            for (JsonNode ci : snapshot.path("chunkIndexes")) {
                String newChunkId = idMap.get(ci.path("chunk_id").asText());
                db.upsertChunkIndex(
                        newChunkId,
                        ci.path("summary").asText(""),
                        ci.path("knowledge_points").asText("[]"),
                        ci.path("priority").asText("了解"),
                        ci.path("source").asText("LLM")
                );
            }

            JsonNode km = snapshot.path("knowledgeMap");
            if (!km.isMissingNode() && !km.isNull()) {
                String remappedTree = remapEmbeddedJson(km.path("tree_json").asText("{}"), idMap);
                db.updateSql("""
                        INSERT INTO knowledge_map(course_id,version,tree_json,source,chunk_count,est_tokens,created_at)
                        VALUES(?,?,?,?,?,?,?)""",
                        newCourseId,
                        km.path("version").asInt(1),
                        remappedTree,
                        km.path("source").asText("RULE"),
                        km.path("chunk_count").asInt(0),
                        km.path("est_tokens").asInt(0),
                        now);
            }

            JsonNode eb = snapshot.path("examBlueprint");
            if (!eb.isMissingNode() && !eb.isNull()) {
                String remappedItems = remapEmbeddedJson(eb.path("items_json").asText("{}"), idMap);
                db.updateSql("""
                        INSERT INTO exam_blueprint(course_id,items_json,created_at)
                        VALUES(?,?,?)""",
                        newCourseId, remappedItems, now);
            }

            JsonNode cis = snapshot.path("courseIndexState");
            db.updateSql("""
                    INSERT INTO course_index_state(course_id,current_revision,consistency_status,
                      current_map_version,current_blueprint_revision,updated_at)
                    VALUES(?,?,?,?,?,?)""",
                    newCourseId,
                    cis.path("current_revision").asInt(0),
                    cis.path("consistency_status").asText("CURRENT"),
                    cis.path("current_map_version").asInt(1),
                    cis.path("current_blueprint_revision").asInt(0),
                    now);

            JsonNode ij = snapshot.path("indexJob");
            if (!ij.isMissingNode() && !ij.isNull()) {
                long idxDur = Math.max(1000L,
                        ij.path("finished_at").asLong(0) - ij.path("created_at").asLong(0));
                String newJobId = Json.id();
                db.updateSql("""
                        INSERT INTO index_job(job_id,course_id,owner_id,is_current,current_run_id,
                          status,phase,total_chunks,processed_chunks,total_files,processed_files,
                          failed_files,current_files_json,current_file_overflow,batch_index,batch_count,
                          map_version,map_complete,mode,token_budget,tokens_used,stop_reason,last_error,
                          snapshot_revision,snapshot_saved_at,created_at,updated_at,finished_at)
                        VALUES(?,?,?,1,NULL,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                        newJobId,
                        newCourseId,
                        userId,
                        ij.path("status").asText("DONE"),
                        ij.path("phase").asText("DONE"),
                        ij.path("total_chunks").asInt(0),
                        ij.path("processed_chunks").asInt(0),
                        ij.path("total_files").asInt(0),
                        ij.path("processed_files").asInt(0),
                        ij.path("failed_files").asInt(0),
                        textOrNull(ij, "current_files_json"),
                        ij.path("current_file_overflow").asInt(0),
                        ij.path("batch_index").asInt(0),
                        ij.path("batch_count").asInt(0),
                        ij.path("map_version").asInt(1),
                        ij.path("map_complete").asInt(1),
                        ij.path("mode").asText("llm"),
                        ij.path("token_budget").asInt(0),
                        ij.path("tokens_used").asInt(0),
                        textOrNull(ij, "stop_reason"),
                        textOrNull(ij, "last_error"),
                        ij.path("snapshot_revision").asInt(1),
                        now,
                        now - idxDur,
                        now,
                        now);
            }

            for (JsonNode qf : snapshot.path("questionFamilies")) {
                String newFamilyId = idMap.get(qf.path("family_id").asText());
                String repUnitId = remapId(textOrNull(qf, "representative_unit_id"), idMap);
                db.updateSql("""
                        INSERT INTO question_family(family_id,course_id,exact_key,near_fingerprint,
                          representative_unit_id,created_at)
                        VALUES(?,?,?,?,?,?)""",
                        newFamilyId,
                        newCourseId,
                        qf.path("exact_key").asText(),
                        textOrNull(qf, "near_fingerprint"),
                        repUnitId,
                        now);
            }

            for (JsonNode qu : snapshot.path("questionUnits")) {
                String newUnitId = idMap.get(qu.path("unit_id").asText());
                String newFamilyId = idMap.get(qu.path("family_id").asText());
                String newDocId = idMap.get(qu.path("document_id").asText());
                db.updateSql("""
                        INSERT INTO question_unit(unit_id,family_id,course_id,document_id,source_role,
                          ordinal,stem,full_text,answer_text,analysis_text,chapter_numbers_json,
                          source_revision,status,created_at)
                        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                        newUnitId,
                        newFamilyId,
                        newCourseId,
                        newDocId,
                        qu.path("source_role").asText("HOMEWORK"),
                        qu.path("ordinal").asInt(0),
                        qu.path("stem").asText(),
                        qu.path("full_text").asText(),
                        textOrNull(qu, "answer_text"),
                        textOrNull(qu, "analysis_text"),
                        qu.path("chapter_numbers_json").asText("[]"),
                        qu.path("source_revision").asLong(0),
                        qu.path("status").asText("ACTIVE"),
                        now);
            }

            for (JsonNode quc : snapshot.path("questionUnitChunks")) {
                String newUnitId = idMap.get(quc.path("unit_id").asText());
                String newChunkId = idMap.get(quc.path("chunk_id").asText());
                db.updateSql("""
                        INSERT INTO question_unit_chunk(unit_id,part_ordinal,chunk_id,
                          char_start,char_end,loc_kind,loc_start,loc_end)
                        VALUES(?,?,?,?,?,?,?,?)""",
                        newUnitId,
                        quc.path("part_ordinal").asInt(0),
                        newChunkId,
                        nullableInt(quc, "char_start"),
                        nullableInt(quc, "char_end"),
                        quc.path("loc_kind").asText("PAGE"),
                        quc.path("loc_start").asInt(0),
                        quc.path("loc_end").asInt(0));
            }

            db.insertTask(clonedTask);
            if (remappedPlanJson != null) {
                db.setTaskPlan(newTaskId, remappedPlanJson);
            }
            db.updateSql("UPDATE task SET rewrite_count=? WHERE id=?",
                    taskNode.path("rewrite_count").asInt(0), newTaskId);

            for (JsonNode s : snapshot.path("sections")) {
                String newSectionId = idMap.get(s.path("id").asText());
                SectionRow section = new SectionRow(
                        newSectionId,
                        newTaskId,
                        s.path("idx").asInt(0),
                        s.path("chapter").asText(),
                        s.path("html").asText(""),
                        s.path("memory").asText(""),
                        s.path("input_tokens").asInt(0),
                        s.path("output_tokens").asInt(0)
                );
                db.insertSection(section);
                db.updateSql("UPDATE section SET reviewed=?, rewritten=? WHERE id=?",
                        s.path("reviewed").asInt(0),
                        s.path("rewritten").asInt(0),
                        newSectionId);
                clonedSections.add(section);
            }

            for (JsonNode tp : snapshot.path("taskPractices")) {
                String newPracticeId = idMap.get(tp.path("practice_id").asText());
                String newSectionId = remapId(textOrNull(tp, "section_id"), idMap);
                String newFamilyId = remapId(textOrNull(tp, "family_id"), idMap);
                String reusedFrom = remapId(textOrNull(tp, "reused_from_practice_id"), idMap);
                db.updateSql("""
                        INSERT INTO task_practice(practice_id,task_id,section_id,chapter_key,
                          chapter_index,practice_index,stem,answer,analysis,identity_text,
                          source_kind,bank_category,processing,answer_origin,family_id,
                          reused_from_practice_id,cross_chapter_reuse,created_at)
                        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                        newPracticeId,
                        newTaskId,
                        newSectionId,
                        tp.path("chapter_key").asText(),
                        tp.path("chapter_index").asInt(0),
                        tp.path("practice_index").asInt(0),
                        tp.path("stem").asText(),
                        tp.path("answer").asText(""),
                        tp.path("analysis").asText(""),
                        textOrNull(tp, "identity_text"),
                        tp.path("source_kind").asText("BANK"),
                        textOrNull(tp, "bank_category"),
                        textOrNull(tp, "processing"),
                        tp.path("answer_origin").asText("ORIGINAL"),
                        newFamilyId,
                        reusedFrom,
                        tp.path("cross_chapter_reuse").asInt(0),
                        now);
            }

            for (JsonNode tpc : snapshot.path("taskPracticeCitations")) {
                String newPracticeId = idMap.get(tpc.path("practice_id").asText());
                String newTargetId = idMap.getOrDefault(tpc.path("target_id").asText(),
                        tpc.path("target_id").asText());
                db.updateSql("""
                        INSERT INTO task_practice_citation(practice_id,slot_kind,slot,target_id)
                        VALUES(?,?,?,?)""",
                        newPracticeId,
                        tpc.path("slot_kind").asText(),
                        tpc.path("slot").asText(),
                        newTargetId);
            }

            for (JsonNode tqu : snapshot.path("taskQuestionUsages")) {
                String newFamilyId = idMap.get(tqu.path("family_id").asText());
                String firstPracticeId = idMap.get(tqu.path("first_practice_id").asText());
                db.updateSql("""
                        INSERT INTO task_question_usage(task_id,family_id,first_chapter_key,
                          first_chapter_index,first_practice_id,use_count,first_used_at,last_used_at)
                        VALUES(?,?,?,?,?,?,?,?)""",
                        newTaskId,
                        newFamilyId,
                        tqu.path("first_chapter_key").asText(),
                        tqu.path("first_chapter_index").asInt(0),
                        firstPracticeId,
                        tqu.path("use_count").asInt(1),
                        now,
                        now);
            }

            for (JsonNode trace : snapshot.path("agentTraces")) {
                String scope = trace.path("scope").asText("task");
                String traceTaskId = "course".equals(scope) ? "course:" + newCourseId : newTaskId;
                db.updateSql("""
                        INSERT INTO agent_trace(task_id,user_id,agent,model,prompt_tokens,
                          cache_hit_tokens,completion_tokens,latency_ms,created_at,chapter,
                          success,error_code,request_id,index_run_id)
                        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,NULL,NULL)""",
                        traceTaskId,
                        userId,
                        trace.path("agent").asText(),
                        trace.path("model").asText("deepseek-flash"),
                        trace.path("prompt_tokens").asInt(0),
                        trace.path("cache_hit_tokens").asInt(0),
                        trace.path("completion_tokens").asInt(0),
                        trace.path("latency_ms").asLong(0),
                        now,
                        textOrNull(trace, "chapter"),
                        trace.path("success").asInt(1),
                        textOrNull(trace, "error_code"));
            }
            return null;
        });

        try {
            List<PlanChapter> planChapters = parsePlanChapters(remappedPlanJson);
            String html = guideAssembler.assemble(clonedCourse, clonedTask, clonedSections, docMap, planChapters);
            Files.createDirectories(outputPath.getParent());
            Files.writeString(outputPath, html, StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("预置示例指南 HTML 组装失败 user={} task={}", userId, newTaskId, e);
        }

        return Optional.of(new ProvisionedDemo(newCourseId, newTaskId));
    }

    private JsonNode loadSnapshot() {
        if (loadAttempted) {
            return cachedSnapshot;
        }
        synchronized (this) {
            if (loadAttempted) {
                return cachedSnapshot;
            }
            try (InputStream in = DemoCourseProvisioner.class.getResourceAsStream(SNAPSHOT_RESOURCE)) {
                if (in == null) {
                    log.info("未找到示例课程快照资源: {}", SNAPSHOT_RESOURCE);
                    cachedSnapshot = null;
                } else {
                    cachedSnapshot = Json.MAPPER.readTree(in);
                }
            } catch (Exception e) {
                log.warn("读取示例课程快照失败: {}", e.toString());
                cachedSnapshot = null;
            } finally {
                loadAttempted = true;
            }
            return cachedSnapshot;
        }
    }

    private static Map<String, String> buildIdMap(JsonNode snapshot) {
        Map<String, String> map = new HashMap<>();
        registerId(map, snapshot.path("course").path("id").asText());
        registerId(map, snapshot.path("task").path("id").asText());
        for (JsonNode d : snapshot.path("documents")) {
            registerId(map, d.path("id").asText());
        }
        for (JsonNode c : snapshot.path("chunks")) {
            registerId(map, c.path("id").asText());
        }
        for (JsonNode qf : snapshot.path("questionFamilies")) {
            registerId(map, qf.path("family_id").asText());
        }
        for (JsonNode qu : snapshot.path("questionUnits")) {
            registerId(map, qu.path("unit_id").asText());
        }
        for (JsonNode s : snapshot.path("sections")) {
            registerId(map, s.path("id").asText());
        }
        for (JsonNode tp : snapshot.path("taskPractices")) {
            registerId(map, tp.path("practice_id").asText());
        }
        return map;
    }

    private static void registerId(Map<String, String> map, String oldId) {
        if (oldId != null && !oldId.isBlank() && !map.containsKey(oldId)) {
            map.put(oldId, Json.id());
        }
    }

    private static String remapId(String oldId, Map<String, String> idMap) {
        if (oldId == null || oldId.isBlank()) {
            return null;
        }
        return idMap.getOrDefault(oldId, oldId);
    }

    private static String remapEmbeddedJson(String rawJson, Map<String, String> idMap) {
        if (rawJson == null || rawJson.isBlank()) {
            return rawJson;
        }
        try {
            JsonNode tree = Json.MAPPER.readTree(rawJson);
            JsonNode remapped = remapNode(tree, idMap);
            return Json.MAPPER.writeValueAsString(remapped);
        } catch (Exception e) {
            return rawJson;
        }
    }

    private static JsonNode remapNode(JsonNode node, Map<String, String> idMap) {
        if (node == null || node.isNull()) {
            return node;
        }
        if (node.isTextual()) {
            String value = node.asText();
            String mapped = idMap.get(value);
            return mapped == null ? node : Json.MAPPER.getNodeFactory().textNode(mapped);
        }
        if (node.isArray()) {
            ArrayNode arr = Json.MAPPER.createArrayNode();
            node.forEach(item -> arr.add(remapNode(item, idMap)));
            return arr;
        }
        if (node.isObject()) {
            ObjectNode obj = Json.MAPPER.createObjectNode();
            node.fields().forEachRemaining(entry -> {
                String key = idMap.getOrDefault(entry.getKey(), entry.getKey());
                obj.set(key, remapNode(entry.getValue(), idMap));
            });
            return obj;
        }
        return node;
    }

    private static List<PlanChapter> parsePlanChapters(String planJson) {
        if (planJson == null || planJson.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = Json.MAPPER.readTree(planJson);
            List<PlanChapter> chapters = new ArrayList<>();
            for (JsonNode node : root.path("chapters")) {
                List<String> ids = new ArrayList<>();
                node.path("chunkIds").forEach(n -> ids.add(n.asText()));
                Map<String, String> citations = new LinkedHashMap<>();
                node.path("citations").fields()
                        .forEachRemaining(e -> citations.put(e.getKey(), e.getValue().asText()));
                chapters.add(new PlanChapter(
                        node.path("chapter").asText(),
                        ids,
                        node.path("estTokens").asInt(),
                        citations,
                        node.path("depth").asText("standard"),
                        node.path("practiceCount").asInt(0)
                ));
            }
            return chapters;
        } catch (Exception e) {
            return List.of();
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? null : value.asText();
    }

    private static Integer nullableInt(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? null : value.asInt();
    }
}
