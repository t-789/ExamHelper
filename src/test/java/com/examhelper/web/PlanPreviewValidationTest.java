package com.examhelper.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.Course;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.store.Db;
import com.examhelper.util.Json;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/** R2/R5：计划预览必须区分未传、显式全选、显式空选，并逐项校验章号与题量。 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "examhelper.data-dir=target/test-data/plan-preview-validation",
        "examhelper.import-roots=",
        "examhelper.llm.api-key=",
        "examhelper.llm.mock=false",
        "examhelper.auth.enabled=false"
})
class PlanPreviewValidationTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    Db db;

    @Test
    void rejectsEmptyInvalidAndUnknownSelections() throws Exception {
        String courseId = seed("c-plan-1");

        assertError(courseId, "{\"chapterNames\":[]}", "EMPTY_CHAPTER_SELECTION");
        assertError(courseId, "{\"chapters\":[0]}", "INVALID_CHAPTER_SELECTION");
        assertError(courseId, "{\"chapters\":[3,99]}", "RANGE_NOT_MATCHED");
        assertError(courseId, "{\"chapterNames\":[\"第一章\"],\"practiceTotal\":1.5}",
                "INVALID_PRACTICE_COUNT");
    }

    @Test
    void acceptsExplicitSelectionAndReportsConflicts() throws Exception {
        String courseId = seed("c-plan-2");

        JsonNode ok = preview(courseId, "{\"chapterNames\":[\"第三章\"],"
                + "\"depth\":\"brief\",\"practiceTotal\":5}");
        assertEquals(1, ok.path("chapters").size());
        assertEquals("第三章", ok.path("chapters").get(0).path("chapter").asText());
        assertEquals("brief", ok.path("chapters").get(0).path("depth").asText());
        assertEquals(5, ok.path("practiceTotal").asInt());
        assertEquals(0, ok.path("conflicts").size());

        JsonNode conflict = preview(courseId, "{\"request\":\"只复习第三章\","
                + "\"chapterNames\":[\"第一章\",\"第二章\",\"第三章\"]}");
        assertTrue(conflict.path("conflicts").size() > 0,
                "补充说明范围与全选控件冲突时应提示，不能静默覆盖");
    }

    @Test
    void rejectsPracticeOnLookupCourse() throws Exception {
        String courseId = "c-plan-lookup-" + Json.id();
        db.insertCourse(new Course(courseId, "开卷课", "LOOKUP", System.currentTimeMillis()), null);
        seedFile(courseId, "d1", "第一章/a.pptx");

        assertError(courseId, "{\"chapterNames\":[\"第一章\"],\"practiceTotal\":5}",
                "LOOKUP_NO_PRACTICE");
    }

    private void assertError(String courseId, String body, String code) throws Exception {
        MvcResult result = mvc.perform(post("/api/courses/{id}/plan/preview", courseId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andReturn();
        JsonNode node = Json.MAPPER.readTree(result.getResponse()
                .getContentAsString(StandardCharsets.UTF_8));
        assertEquals(code, node.path("code").asText(), node.toString());
    }

    private JsonNode preview(String courseId, String body) throws Exception {
        MvcResult result = mvc.perform(post("/api/courses/{id}/plan/preview", courseId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        return Json.MAPPER.readTree(result.getResponse()
                .getContentAsString(StandardCharsets.UTF_8));
    }

    private String seed(String prefix) {
        String courseId = prefix + "-" + Json.id();
        db.insertCourse(new Course(courseId, "计划校验-" + courseId, "HARD",
                System.currentTimeMillis()), null);
        seedFile(courseId, "d1", "第一章/a.pptx");
        seedFile(courseId, "d2", "第二章/a.pptx");
        seedFile(courseId, "d3", "第三章/a.pptx");
        return courseId;
    }

    private void seedFile(String courseId, String documentId, String relPath) {
        String docId = documentId + "-" + courseId;
        db.insertDocument(new DocumentRow(docId, courseId, relPath, "pptx", "LECTURE",
                1, 100, 100, 0, null, "OK", 100, 0, 0), "sha-" + docId);
        db.insertChunk(new ChunkRow(docId + "-c0", docId, courseId, 0,
                1, 1, "SLIDE", relPath, "用于计划校验的课程片段内容，长度足够生成摘要。",
                10, null, "了解"));
    }
}