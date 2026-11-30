package com.examhelper.review;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.DocumentRow;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/** 规则质检 R1–R6：致命/警告分级与触发条件。 */
class ReviewRuleSetTest {

    private static final String BADGE = "<span class=\"badge must\">必会</span>";

    @Test
    void r1UnmappedSlotIsFatal() {
        List<ReviewFinding> findings = check(
                "<h2>第一章</h2><article class=\"topic\"><h3>知识点</h3><p>" + BADGE
                        + "概率定义 [S9]</p></article>",
                Map.of("S1", "k1"), Map.of("k1", chunk("k1", 3)));
        assertRule(findings, "R1", ReviewFinding.FATAL);
    }

    @Test
    void r2UnusedCitationIsWarning() {
        List<ReviewFinding> findings = check(
                "<h2>第一章</h2><article class=\"topic\"><h3>知识点</h3><p>" + BADGE
                        + "概率定义 [S1]</p></article>",
                Map.of("S1", "k1", "S2", "k2"),
                Map.of("k1", chunk("k1", 3), "k2", chunk("k2", 7)));
        assertRule(findings, "R2", ReviewFinding.WARNING);
        assertTrue(findings.stream().noneMatch(f -> "R1".equals(f.rule())));
    }

    @Test
    void r3NoValidSourceIsFatal() {
        List<ReviewFinding> findings = check(
                "<h2>第一章</h2><article class=\"topic\"><h3>知识点</h3><p>" + BADGE
                        + "没有任何引用的内容</p></article>",
                Map.of(), Map.of());
        assertRule(findings, "R3", ReviewFinding.FATAL);
    }

    @Test
    void r4MissingLocationIsFatal() {
        List<ReviewFinding> findings = check(
                "<h2>第一章</h2><article class=\"topic\"><h3>知识点</h3><p>" + BADGE
                        + "概率定义 [S1]</p></article>",
                Map.of("S1", "k1"), Map.of("k1", chunk("k1", 0)));
        assertRule(findings, "R4", ReviewFinding.FATAL);
    }

    @Test
    void r5MissingPriorityBadgeIsWarning() {
        List<ReviewFinding> findings = check(
                "<h2>第一章</h2><article class=\"topic\"><h3>知识点</h3><p>概率定义 [S1]</p></article>",
                Map.of("S1", "k1"), Map.of("k1", chunk("k1", 3)));
        assertRule(findings, "R5", ReviewFinding.WARNING);
    }

    @Test
    void r6TemplatePlaceholderIsFatal() {
        List<ReviewFinding> findings = check(
                "<h2>第一章</h2><article class=\"topic\"><h3>知识点</h3><p>" + BADGE
                        + "{{CONTENT}} [S1]</p></article>",
                Map.of("S1", "k1"), Map.of("k1", chunk("k1", 3)));
        assertRule(findings, "R6", ReviewFinding.FATAL);
    }

    @Test
    void r6DoesNotFalsePositiveOnNestedLatexBraces() {
        String html = "<h2>第二章</h2><article class=\"topic\"><h3>正态与超几何</h3><p>" + BADGE
                + "密度函数 \\(\\varphi(x)=\\frac{1}{\\sqrt{2\\pi}}e^{-x^2/2}\\)，"
                + "分布律 \\[P\\{X=k\\}=\\frac{\\binom{M}{k}\\binom{N-M}{n-k}}{\\binom{N}{n}}\\] [S1]</p></article>";
        List<ReviewFinding> findings = check(html, Map.of("S1", "k1"), Map.of("k1", chunk("k1", 3)));
        assertTrue(findings.stream().noneMatch(f -> "R6".equals(f.rule())),
                "嵌套 LaTeX 花括号 }} 不应误触发 R6: " + findings);
    }

    @Test
    void r6EmptyChapterIsFatal() {
        List<ReviewFinding> findings = check("<h2>第一章</h2>", Map.of(), Map.of());
        assertRule(findings, "R6", ReviewFinding.FATAL);
    }

    private static List<ReviewFinding> check(String html, Map<String, String> slots,
                                             Map<String, ChunkRow> chunks) {
        Map<String, DocumentRow> docs = Map.of("d1", doc());
        Function<String, ChunkRow> chunkLookup = chunks::get;
        Function<String, DocumentRow> docLookup = docs::get;
        return ReviewRules.check("第一章", html, slots, chunkLookup, docLookup);
    }

    private static void assertRule(List<ReviewFinding> findings, String rule, String severity) {
        assertTrue(findings.stream().anyMatch(f -> rule.equals(f.rule()) && severity.equals(f.severity())),
                "应包含 " + rule + "/" + severity + "，实际：" + findings);
    }

    private static ChunkRow chunk(String id, int locStart) {
        return new ChunkRow(id, "d1", "c1", 0, locStart, locStart, "SLIDE", "h",
                "材料正文", 10, "摘要", "必会");
    }

    private static DocumentRow doc() {
        return new DocumentRow("d1", "c1", "chap1/a.pptx", "pptx", "LECTURE",
                9, 100, 90, 0, "", "OK", 63, 0, 0);
    }
}