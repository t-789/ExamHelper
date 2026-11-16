package com.examhelper.index;

import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.KnowledgeMapRow;
import com.examhelper.store.Db;
import com.examhelper.util.Json;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 产物校验：知识地图与考试蓝图落库后可读、结构完整、来源可追溯，
 * 才允许把 index_job 标记为 DONE（mapComplete=1）。
 */
@Component
public class IndexProductValidator {

    public static final String MAP_INVALID = "INDEX_MAP_INVALID";
    public static final String BLUEPRINT_INVALID = "INDEX_BLUEPRINT_INVALID";

    public record Result(boolean valid, String error) {
        static Result ok() {
            return new Result(true, null);
        }

        static Result invalid(String error) {
            return new Result(false, error);
        }
    }

    private final Db db;

    public IndexProductValidator(Db db) {
        this.db = db;
    }

    /** 校验章→节→知识点层级、节点 chunkId/来源文件归属与全量计划覆盖。 */
    public Result validateKnowledgeMap(String courseId, KnowledgeMapRow map) {
        if (map == null || map.version() <= 0) {
            return Result.invalid(MAP_INVALID);
        }
        List<ChunkRow> chunks = db.listChunks(courseId);
        if (chunks.isEmpty()) {
            return Result.invalid(MAP_INVALID);
        }
        Map<String, ChunkRow> chunkById = new HashMap<>();
        for (ChunkRow chunk : chunks) {
            chunkById.put(chunk.id(), chunk);
        }
        Set<String> plan = chunkById.keySet();
        Set<String> paths = new HashSet<>();
        for (DocumentRow document : db.listDocuments(courseId)) {
            paths.add(document.relPath());
        }
        JsonNode root = parse(map.treeJson());
        if (root == null) {
            return Result.invalid(MAP_INVALID);
        }
        JsonNode chapters = root.path("chapters");
        if (!chapters.isArray() || chapters.isEmpty()) {
            return Result.invalid(MAP_INVALID);
        }
        Set<String> covered = new LinkedHashSet<>();
        for (JsonNode chapter : chapters) {
            if (chapter.path("name").asText("").isBlank()) {
                return Result.invalid(MAP_INVALID);
            }
            JsonNode sections = chapter.path("sections");
            if (!sections.isArray() || sections.isEmpty()) {
                return Result.invalid(MAP_INVALID);
            }
            for (JsonNode section : sections) {
                String documentId = section.path("documentId").asText("");
                String documentPath = section.path("documentPath").asText("");
                if (documentId.isBlank() || !paths.contains(documentPath)) {
                    return Result.invalid(MAP_INVALID);
                }
                JsonNode chunkIds = section.path("chunkIds");
                JsonNode points = section.path("points");
                if (!chunkIds.isArray() || chunkIds.isEmpty() || !points.isArray()
                        || points.size() != chunkIds.size()) {
                    return Result.invalid(MAP_INVALID);
                }
                for (JsonNode point : points) {
                    ChunkRow chunk = chunkById.get(point.path("chunkId").asText(""));
                    if (chunk == null || !documentId.equals(chunk.documentId())) {
                        return Result.invalid(MAP_INVALID);
                    }
                    covered.add(chunk.id());
                }
            }
        }
        if (!covered.equals(plan) || map.chunkCount() != covered.size()) {
            return Result.invalid(MAP_INVALID);
        }
        return Result.ok();
    }

    /** 无 EXAM/HOMEWORK 文档时 items=[] 合法；有条目时必须可追溯章节、数量与来源文件。 */
    public Result validateExamBlueprint(String courseId, String json) {
        if (json == null || json.isBlank()) {
            return Result.invalid(BLUEPRINT_INVALID);
        }
        JsonNode root = parse(json);
        if (root == null) {
            return Result.invalid(BLUEPRINT_INVALID);
        }
        JsonNode items = root.path("items");
        if (!items.isArray()) {
            return Result.invalid(BLUEPRINT_INVALID);
        }
        Set<String> paths = new HashSet<>();
        for (DocumentRow document : db.listDocuments(courseId)) {
            paths.add(document.relPath());
        }
        for (JsonNode item : items) {
            if (item.path("chapter").asText("").isBlank()
                    || item.path("chunkCount").asInt(0) <= 0) {
                return Result.invalid(BLUEPRINT_INVALID);
            }
            JsonNode files = item.path("sourceFiles");
            if (!files.isArray() || files.isEmpty()) {
                return Result.invalid(BLUEPRINT_INVALID);
            }
            for (JsonNode file : files) {
                if (!paths.contains(file.asText(""))) {
                    return Result.invalid(BLUEPRINT_INVALID);
                }
            }
        }
        return Result.ok();
    }

    private static JsonNode parse(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return Json.MAPPER.readTree(json);
        } catch (Exception e) {
            return null;
        }
    }
}