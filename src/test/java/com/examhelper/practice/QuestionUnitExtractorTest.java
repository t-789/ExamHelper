package com.examhelper.practice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.model.Models.ChunkRow;
import java.util.List;
import org.junit.jupiter.api.Test;

class QuestionUnitExtractorTest {

    private final QuestionUnitExtractor extractor = new QuestionUnitExtractor();

    @Test
    void splitsOneChunkAndJoinsCrossChunkQuestion() {
        List<ChunkRow> chunks = List.of(
                chunk("k1", 0, 1, "第一题 求极限\n已知函数连续\n第二题 求导数\n已知可导"),
                chunk("k2", 1, 2, "继续题干\n答案：2\n解析：按定义求导"),
                chunk("k3", 2, 3, "第三题 判断收敛\n说明理由"));
        List<QuestionUnitExtractor.Draft> drafts = extractor.extract(chunks);

        assertEquals(3, drafts.size());
        assertEquals(2, drafts.get(1).locations().size(), "第二题应跨两个片段");
        assertTrue(drafts.get(1).fullText().contains("继续题干"));
        assertEquals("2", drafts.get(1).answerText());
        assertTrue(drafts.get(2).chapterNumbers().isEmpty());
    }

    @Test
    void skipsAnswerOnlyAndBlankStems() {
        List<ChunkRow> chunks = List.of(
                chunk("k1", 0, 1, "答案：只有答案\n解析：无题干"),
                chunk("k2", 1, 2, "第一题\n有效题干"));
        List<QuestionUnitExtractor.Draft> drafts = extractor.extract(chunks);
        assertEquals(1, drafts.size());
        assertTrue(drafts.get(0).stem().contains("有效题干"));
    }

    @Test
    void identityNormalizesSpacingAndQuestionNumberOnly() {
        QuestionIdentityService identity = new QuestionIdentityService();
        assertEquals(identity.exactKey("第一题 已知 函数 连续"),
                identity.exactKey("已知函数连续"));
        assertFalse(identity.nearFingerprint("已知函数连续").equals(
                identity.nearFingerprint("已知函数可导")));
    }

    private static ChunkRow chunk(String id, int seq, int page, String text) {
        return new ChunkRow(id, "d1", "c1", seq, page, page, "PAGE", "第一章", text, 10,
                "摘要", "常考");
    }
}