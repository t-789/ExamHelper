package com.examhelper.index;

import com.examhelper.agent.KnowledgeMap;
import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.KnowledgeMapRow;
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
 * 知识地图持久化：章 → 节（文件）→ 知识点（块），带版本与章节 token 估算。
 * 章节名做归一（chap2-xxx → 第二章 xxx），同章异写合并。
 */
@Component
public class KnowledgeMapBuilder {

    private final Db db;

    public KnowledgeMapBuilder(Db db) {
        this.db = db;
    }

    public KnowledgeMapRow build(String courseId) {
        List<DocumentRow> docs = db.listDocuments(courseId);
        List<ChunkRow> chunks = db.listChunks(courseId);
        Map<String, DocumentRow> docById = new LinkedHashMap<>();
        docs.forEach(d -> docById.put(d.id(), d));

        List<KnowledgeMap.Chapter> chapters = KnowledgeMap.build(docs, chunks);
        Map<String, List<KnowledgeMap.Chapter>> merged = new LinkedHashMap<>();
        for (KnowledgeMap.Chapter chapter : chapters) {
            String name = KnowledgeMap.normalizeChapterName(chapter.name());
            merged.computeIfAbsent(name, k -> new ArrayList<>()).add(chapter);
        }

        ObjectNode root = Json.MAPPER.createObjectNode();
        root.put("courseId", courseId);
        ArrayNode chapterNodes = root.putArray("chapters");
        int totalChunks = 0;
        int totalTokens = 0;

        for (Map.Entry<String, List<KnowledgeMap.Chapter>> entry : merged.entrySet()) {
            List<ChunkRow> chapterChunks = new ArrayList<>();
            List<DocumentRow> chapterDocs = new ArrayList<>();
            for (KnowledgeMap.Chapter chapter : entry.getValue()) {
                chapterChunks.addAll(chapter.chunks());
                chapterDocs.addAll(chapter.documents());
            }
            totalChunks += chapterChunks.size();
            int estTokens = chapterChunks.stream().mapToInt(ChunkRow::estTokens).sum();
            totalTokens += estTokens;

            ObjectNode chapterNode = chapterNodes.addObject();
            chapterNode.put("name", entry.getKey());
            chapterNode.put("estTokens", estTokens);
            chapterNode.put("chunkCount", chapterChunks.size());
            ArrayNode files = chapterNode.putArray("sourceFiles");
            chapterDocs.stream().map(DocumentRow::relPath).distinct().forEach(files::add);

            Map<String, List<ChunkRow>> byDoc = new LinkedHashMap<>();
            for (ChunkRow c : chapterChunks) {
                byDoc.computeIfAbsent(c.documentId(), k -> new ArrayList<>()).add(c);
            }
            ArrayNode sections = chapterNode.putArray("sections");
            for (Map.Entry<String, List<ChunkRow>> section : byDoc.entrySet()) {
                DocumentRow doc = docById.get(section.getKey());
                ObjectNode sectionNode = sections.addObject();
                sectionNode.put("name", doc == null ? "未知文件" : stem(doc.relPath()));
                sectionNode.put("documentId", section.getKey());
                sectionNode.put("documentPath", doc == null ? "" : doc.relPath());
                sectionNode.put("estTokens",
                        section.getValue().stream().mapToInt(ChunkRow::estTokens).sum());
                ArrayNode chunkIds = sectionNode.putArray("chunkIds");
                ArrayNode points = sectionNode.putArray("points");
                for (ChunkRow c : section.getValue()) {
                    chunkIds.add(c.id());
                    ObjectNode point = points.addObject();
                    point.put("chunkId", c.id());
                    point.put("summary", c.summary() == null ? "" : c.summary());
                    point.put("priority", c.priority() == null ? "了解" : c.priority());
                    point.put("locKind", c.locKind());
                    point.put("locStart", c.locStart());
                }
            }
        }
        db.saveKnowledgeMap(courseId, Json.write(root), totalChunks, totalTokens);
        return db.latestKnowledgeMap(courseId);
    }

    private static String stem(String relPath) {
        String name = relPath.substring(relPath.lastIndexOf('/') + 1);
        return name.replaceAll("\\.[^.]+$", "");
    }
}