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

/** 高危急回归：plan.chunkIds 顺序被打乱后，出处锚点仍必须指向原页。 */
class GuideCitationTest {

    @TempDir
    Path dir;

    @Test
    void citationsStayCorrectWhenPlanChunkOrderShuffled() {
        Db db = new Db(props());
        db.init();
        db.insertCourse(new Course("c1", "概率论", "HARD", 0));
        db.insertDocument(doc("d1"), "sha");
        db.insertChunk(chunk("k1", 3, "第一段：条件概率定义"));
        db.insertChunk(chunk("k2", 7, "第二段：全概率公式"));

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
                new ExamHelperProperties.Plan(4000, "standard", 30),
                new ExamHelperProperties.Retrieve(8),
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