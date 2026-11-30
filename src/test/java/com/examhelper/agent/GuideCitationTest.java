package com.examhelper.agent;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.config.ExamHelperProperties;
import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.Course;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.SectionRow;
import com.examhelper.model.Models.TaskRow;
import com.examhelper.store.Db;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 高危急回归：plan.chunkIds 顺序被打乱后，出处锚点仍必须指向原页；同时验证出处摘要与清洗输出。 */
class GuideCitationTest {

    @TempDir
    Path dir;

    @Test
    void citationsStayCorrectWhenPlanChunkOrderShuffled() {
        Db db = new Db(props());
        db.init();
        db.insertCourse(new Course("c1", "概率论", "HARD", 0));
        db.insertDocument(doc("d1"), "sha");
        String longSummary = "这是一段超过六十个字但不到一百八十个字的完整中文摘要，用来确认出处索引不会像过去那样被生硬截断到六十个字导致语义缺失。";
        db.insertChunk(new ChunkRow("k1", "d1", "c1", 0, 3, 3, "SLIDE", "h",
                "q 第一段：条件概率定义\n\uFFFD \uFFFD \uFFFD", 10, longSummary, "必会"));
        db.insertChunk(chunk("k2", 7, "第二段：全概率公式"));
        db.upsertChunkIndex("k1", longSummary, "[\"条件概率\",\"乘法公式\"]", "必会", "LLM");

        List<SectionRow> sections = List.of(new SectionRow("s1", "t1", 0, "第一章",
                "<p>知识点甲 [S1]</p><p>知识点乙 [S2]</p>", "{}", 0, 0));
        // 计划中的 chunkIds 故意反序，citations 才是权威映射
        List<GenerateService.PlanChapter> plan = List.of(new GenerateService.PlanChapter(
                "第一章", List.of("k2", "k1"), 20, Map.of("S1", "k1", "S2", "k2"), "standard", 0));

        GuideAssembler assembler = new GuideAssembler(db);
        String html = assembler.assemble(new Course("c1", "概率论", "HARD", 0),
                new TaskRow("t1", "c1", "整理", "DONE", null, 0, null, 0, 0,
                        null, "standard", true, null, 0, null),
                sections, Map.of("d1", doc("d1")), plan);

        assertFalse(html.contains("[S1]"), "引用应被替换");
        assertTrue(html.contains("href=\"#src-k1\""), "S1 应指向 k1");
        assertTrue(html.contains("href=\"#src-k2\""), "S2 应指向 k2");
        assertTrue(html.contains("第 3 张"), "k1 的定位应为第 3 张");
        assertTrue(html.contains("第 7 张"), "k2 的定位应为第 7 张");
        assertTrue(html.contains(longSummary), "出处索引应展示完整摘要而非 60 字截断");
        assertTrue(html.contains("class=\"kp-tag\">条件概率</span>"));
        assertTrue(html.contains("展开原始抽取文本（供核对）"));
        assertTrue(html.contains("提示：本页包含公式或图示"));
        assertTrue(html.contains("• 第一段：条件概率定义"));
        assertFalse(html.contains("\uFFFD"), "展示文本不应残留 U+FFFD");
        assertTrue(html.contains("id=\"unmastered-only\""), "独立 HTML 应包含只看未掌握筛选");
        assertTrue(html.contains("id=\"self-test-toggle\""), "独立 HTML 应包含自测模式切换");
        assertTrue(html.contains("id=\"src-drawer\""), "独立 HTML 应包含原文出处侧栏弹窗");
        assertTrue(html.contains("id=\"backlast\""), "独立 HTML 应包含返回上次位置按钮");
        assertTrue(html.contains("返回上次位置"));
        assertTrue(html.indexOf("id=\"backlast\"") < html.indexOf("id=\"backtop\""),
                "返回上次位置应位于回到顶部上方");
        assertTrue(html.contains("@page { size: A4;"), "独立 HTML 应包含 PDF 导出分页样式");
    }

    @Test
    void unmappedSlotShowsMissingSource() {
        Db db = new Db(props());
        db.init();
        db.insertCourse(new Course("c1", "概率论", "HARD", 0));
        db.insertDocument(doc("d1"), "sha");
        db.insertChunk(chunk("k1", 3, "第一段"));
        List<SectionRow> sections = List.of(new SectionRow("s1", "t1", 0, "第一章",
                "<p>引用错误 [S9]</p>", "{}", 0, 0));
        List<GenerateService.PlanChapter> plan = List.of(new GenerateService.PlanChapter(
                "第一章", List.of("k1"), 10, Map.of("S1", "k1"), "standard", 0));

        String html = new GuideAssembler(db).assemble(new Course("c1", "概率论", "HARD", 0),
                new TaskRow("t1", "c1", "整理", "DONE", null, 0, null, 0, 0,
                        null, "standard", true, null, 0, null),
                sections, Map.of("d1", doc("d1")), plan);

        assertTrue(html.contains("来源缺失"), "未映射槽位不得伪装成有出处");
    }

    private ExamHelperProperties props() {
        return new ExamHelperProperties(dir.toString(), "",
                new ExamHelperProperties.Llm("", "", "flash", "pro", 180, "true", 3),
                new ExamHelperProperties.Index(20, 3, "auto", 6144),
                new ExamHelperProperties.Plan(10000, "standard", 30),
                new ExamHelperProperties.Retrieve(24),
                new ExamHelperProperties.Write(3000, 12000),
                new ExamHelperProperties.Review(false, 1, 400, ""),
                new ExamHelperProperties.Quota(false, 200000, 1000000, 200, 2000000),
                new ExamHelperProperties.Baseline(0.7, 0.7),
                new ExamHelperProperties.Auth(false, 168, 5, 15, "admin", "", 120000, false, true),
                new ExamHelperProperties.Invite(8, 50000L, 50, false));
    }

    private static DocumentRow doc(String id) {
        return new DocumentRow(id, "c1", "chap1/a.pptx", "pptx", "LECTURE",
                9, 100, 90, 0, "", "OK", 63, 0, 0);
    }

    private static ChunkRow chunk(String id, int slide, String text) {
        return new ChunkRow(id, "d1", "c1", 0, slide, slide, "SLIDE", "h",
                text, 10, "摘要", "必会");
    }
}
