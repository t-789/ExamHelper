package com.examhelper.practice;

import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.store.Db;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class QuestionIndexService {

    private static final Logger log = LoggerFactory.getLogger(QuestionIndexService.class);

    private final Db db;
    private final PracticeRepository repository;
    private final QuestionUnitExtractor extractor = new QuestionUnitExtractor();

    public QuestionIndexService(Db db, PracticeRepository repository) {
        this.db = db;
        this.repository = repository;
    }

    public int indexCourse(String courseId) {
        long revision = currentRevision(courseId);
        Map<String, List<ChunkRow>> chunksByDocument = new LinkedHashMap<>();
        for (ChunkRow chunk : db.listChunks(courseId)) {
            chunksByDocument.computeIfAbsent(chunk.documentId(), key -> new ArrayList<>()).add(chunk);
        }
        int units = 0;
        long start = System.currentTimeMillis();
        for (DocumentRow document : db.listDocuments(courseId)) {
            if (!"OK".equals(document.status())
                    || (!"EXAM".equals(document.role()) && !"HOMEWORK".equals(document.role()))) {
                continue;
            }
            List<ChunkRow> chunks = chunksByDocument.getOrDefault(document.id(), List.of());
            chunks.sort(Comparator.comparingInt(ChunkRow::seq));
            List<QuestionUnitExtractor.Draft> drafts = extractor.extract(chunks);
            int saved = repository.replaceDocument(courseId, document.id(), document.role(),
                    revision, drafts);
            units += saved;
            log.info("practice.extract course={} document={} revision={} unitCount={} "
                            + "skippedBoundaryCount={} latencyMs={}",
                    courseId, document.relPath(), revision, saved,
                    Math.max(0, estimateBoundaries(chunks) - saved),
                    System.currentTimeMillis() - start);
        }
        return units;
    }

    public int indexDocument(String courseId, String documentId) {
        DocumentRow document = db.getDocument(documentId);
        if (document == null || !"OK".equals(document.status())) {
            return 0;
        }
        List<ChunkRow> chunks = new ArrayList<>(db.chunksOfDocument(documentId));
        chunks.sort(Comparator.comparingInt(ChunkRow::seq));
        return repository.replaceDocument(courseId, documentId, document.role(),
                currentRevision(courseId), extractor.extract(chunks));
    }

    public long currentRevision(String courseId) {
        return db.countSql("SELECT COALESCE(current_revision,0) FROM course_index_state "
                + "WHERE course_id=?", courseId);
    }

    private static int estimateBoundaries(List<ChunkRow> chunks) {
        String text = chunks.stream().map(c -> c.text() == null ? "" : c.text())
                .collect(java.util.stream.Collectors.joining("\n"));
        int count = 0;
        var matcher = java.util.regex.Pattern.compile(
                "(?m)^[ \\t]*(?:第[ \\t]*[0-9一二三四五六七八九十百]+[ \\t]*题|"
                        + "[0-9]{1,3}[ \\t]*[.、．)）]|[（(][ \\t]*[0-9]{1,3}[ \\t]*[）)]|"
                        + "Q(?:uestion)?[ \\t]*[0-9]{1,5})").matcher(text);
        while (matcher.find()) {
            count++;
        }
        return count;
    }
}