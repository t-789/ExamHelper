package com.examhelper.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.Course;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.QuestionLocation;
import com.examhelper.practice.PracticeRepository;
import com.examhelper.practice.QuestionUnitExtractor;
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

    @Autowired
    PracticeRepository practiceRepository;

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
        assertEquals(5, ok.path("practiceLimit").path("max").asInt());
        assertEquals(2, ok.path("practiceLimit").path("suggested").asInt());
        assertTrue(ok.path("practiceLimit").path("selfMode").asBoolean());
        assertEquals(0, ok.path("conflicts").size());

        JsonNode conflict = preview(courseId, "{\"request\":\"只复习第三章\","
                + "\"chapterNames\":[\"第一章\",\"第二章\",\"第三章\"]}");
        assertTrue(conflict.path("conflicts").size() > 0,
                "补充说明范围与全选控件冲突时应提示，不能静默覆盖");
    }

    @Test
    void enforcesPracticeLimitsForSelfAndBankCourses() throws Exception {
        String selfCourse = seed("c-plan-self");
        assertError(selfCourse, "{\"chapterNames\":[\"第一章\"],\"practiceTotal\":6}",
                "PRACTICE_LIMIT_EXCEEDED");
        assertError(selfCourse,
                "{\"chapterNames\":[\"第一章\",\"第二章\",\"第三章\"],\"practiceTotal\":6}",
                "PRACTICE_LIMIT_EXCEEDED");

        String eightCourse = seedWithBank("c-plan-bank8", 8);
        JsonNode statsNode = stats(eightCourse);
        assertEquals(8, statsNode.path("questionUnits").asInt());

        JsonNode okEight = preview(eightCourse, "{\"chapterNames\":[\"第一章\"],\"practiceTotal\":8}");
        assertEquals(8, okEight.path("practiceLimit").path("bankCount").asInt());
        assertEquals(8, okEight.path("practiceLimit").path("max").asInt());
        assertFalse(okEight.path("practiceLimit").path("selfMode").asBoolean());
        assertError(eightCourse, "{\"chapterNames\":[\"第一章\"],\"practiceTotal\":9}",
                "PRACTICE_LIMIT_EXCEEDED");

        String twentyFiveCourse = seedWithBank("c-plan-bank25", 25);
        JsonNode okTwenty = preview(twentyFiveCourse,
                "{\"chapterNames\":[\"第一章\",\"第二章\",\"第三章\"],\"practiceTotal\":20}");
        assertEquals(25, okTwenty.path("practiceLimit").path("bankCount").asInt());
        assertEquals(20, okTwenty.path("practiceLimit").path("max").asInt());
        assertError(twentyFiveCourse,
                "{\"chapterNames\":[\"第一章\",\"第二章\",\"第三章\"],\"practiceTotal\":21}",
                "PRACTICE_LIMIT_EXCEEDED");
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

    private JsonNode stats(String courseId) throws Exception {
        MvcResult result = mvc.perform(get("/api/courses/{id}/stats", courseId))
                .andExpect(status().isOk())
                .andReturn();
        return Json.MAPPER.readTree(result.getResponse()
                .getContentAsString(StandardCharsets.UTF_8));
    }

    private String seedWithBank(String prefix, int count) {
        String courseId = seed(prefix);
        String examId = "exam-" + courseId;
        db.insertDocument(new DocumentRow(examId, courseId, "期末真题.pdf", "pdf", "EXAM",
                1, 200, 200, 0, null, "OK", 100, 0, 0), "sha-" + examId);
        String chunkId = examId + "-c0";
        db.insertChunk(new ChunkRow(chunkId, examId, courseId, 0, 1, 1, "PAGE",
                "期末真题", "真题题干合集", 50, null, "常考"));
        java.util.List<QuestionUnitExtractor.Draft> drafts = new java.util.ArrayList<>();
        for (int i = 1; i <= count; i++) {
            drafts.add(new QuestionUnitExtractor.Draft(
                    i + ". 求解第 " + i + " 题极限值",
                    i + ". 求解第 " + i + " 题极限值\n答案：" + i,
                    String.valueOf(i),
                    "解析 " + i,
                    java.util.List.of(1),
                    java.util.List.of(new QuestionLocation(chunkId, 0, 0, 10, "PAGE", 1, 1))));
        }
        practiceRepository.replaceDocument(courseId, examId, "EXAM", 0L, drafts);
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