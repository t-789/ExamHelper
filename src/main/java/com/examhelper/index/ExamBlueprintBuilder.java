package com.examhelper.index;

import com.examhelper.agent.KnowledgeMap;
import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.store.Db;
import com.examhelper.util.Json;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 考试蓝图（可降级）：从标记为 EXAM / HOMEWORK 的资料中提取章节权重。
 * 无真题时不产生条目，Planner 全部使用默认权重。
 */
@Component
public class ExamBlueprintBuilder {

    private final Db db;

    public ExamBlueprintBuilder(Db db) {
        this.db = db;
    }

    public String build(String courseId) {
        List<DocumentRow> docs = db.listDocuments(courseId);
        Map<String, DocumentRow> examDocs = new LinkedHashMap<>();
        for (DocumentRow d : docs) {
            if ("EXAM".equals(d.role()) || "HOMEWORK".equals(d.role())) {
                if ("OK".equals(d.status())) {
                    examDocs.put(d.id(), d);
                }
            }
        }
        ObjectNode root = Json.MAPPER.createObjectNode();
        root.put("courseId", courseId);
        ArrayNode items = root.putArray("items");
        if (!examDocs.isEmpty()) {
            Map<String, List<ChunkRow>> byChapter = new LinkedHashMap<>();
            for (ChunkRow c : db.listChunks(courseId)) {
                DocumentRow doc = examDocs.get(c.documentId());
                if (doc == null) {
                    continue;
                }
                String chapter = KnowledgeMap.normalizeChapterName(chapterOf(doc));
                byChapter.computeIfAbsent(chapter, k -> new ArrayList<>()).add(c);
            }
            byChapter.forEach((chapter, chunks) -> {
                ObjectNode item = items.addObject();
                item.put("chapter", chapter);
                item.put("chunkCount", chunks.size());
                item.put("weight", chunks.size() >= 20 ? 1.5 : 1.2);
                ArrayNode files = item.putArray("sourceFiles");
                chunks.stream().map(c -> examDocs.get(c.documentId()).relPath())
                        .distinct().forEach(files::add);
            });
        }
        String json = Json.write(root);
        db.saveExamBlueprint(courseId, json);
        return json;
    }

    private static String chapterOf(DocumentRow doc) {
        String path = doc.relPath();
        int slash = path.lastIndexOf('/');
        if (slash > 0) {
            int prev = path.lastIndexOf('/', slash - 1);
            return path.substring(prev + 1, slash);
        }
        return path.substring(path.lastIndexOf('/') + 1).replaceAll("\\.[^.]+$", "");
    }
}