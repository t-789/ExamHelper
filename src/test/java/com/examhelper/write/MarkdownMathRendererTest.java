package com.examhelper.write;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class MarkdownMathRendererTest {

    @Test
    void preservesInlineAndDisplayLatexWithSubscriptsAndBraces() {
        String md = """
                ## 第二章 一维随机变量

                ### [必会] 超几何分布与标准正态分布

                - 设随机变量序列 \\(X_1, X_2, \\dots, X_n\\) 相互独立 [S1]。
                - 分布律：\\[P\\{X=k\\}=\\frac{\\binom{M}{k}\\binom{N-M}{n-k}}{\\binom{N}{n}}\\]
                - 密度函数：$f(x)=\\frac{1}{\\sqrt{2\\pi}}e^{-x^2/2}$ [S2]。
                - 分段定义：
                $$
                F(x)=\\begin{cases} 0, & x < 0 \\\\ 1 - e^{-\\lambda x}, & x \\ge 0 \\end{cases}
                $$
                """;
        String html = MarkdownMathRenderer.toHtml(md);

        assertTrue(html.contains("<h2>第二章 一维随机变量</h2>"), html);
        assertTrue(html.contains("<h3><span class=\"badge must\">必会</span> 超几何分布与标准正态分布</h3>"), html);
        assertTrue(html.contains("\\(X_1, X_2, \\dots, X_n\\)"), html);
        assertFalse(html.contains("<em>1"), "数学下标下划线不得被转为斜体");
        assertTrue(html.contains("\\[P\\{X=k\\}=\\frac{\\binom{M}{k}\\binom{N-M}{n-k}}{\\binom{N}{n}}\\]"), html);
        assertTrue(html.contains("$f(x)=\\frac{1}{\\sqrt{2\\pi}}e^{-x^2/2}$"), html);
        assertTrue(html.contains("\\begin{cases} 0, & x &lt; 0 \\\\ 1 - e^{-\\lambda x}, & x \\ge 0 \\end{cases}"), html);
        assertTrue(html.contains("<ul><li>"), html);
    }

    @Test
    void rendersTablesBadgesCodeAndPassesThroughExistingHtml() {
        String md = """
                ### [常考] 常见分布速查
                **重点提醒**：注意方差公式。

                | 分布 | 期望 | 方差 |
                |---|---|---|
                | 均匀分布 | \\(\\frac{a+b}{2}\\) | \\(\\frac{(b-a)^2}{12}\\) |

                ```text
                P(A|B) = P(AB)/P(B)
                ```
                """;
        String html = MarkdownMathRenderer.toHtml(md);
        assertTrue(html.contains("<span class=\"badge often\">常考</span>"), html);
        assertTrue(html.contains("<strong>重点提醒</strong>"), html);
        assertTrue(html.contains("<table><thead><tr><th>分布</th><th>期望</th><th>方差</th></tr></thead>"), html);
        assertTrue(html.contains("<td>\\(\\frac{(b-a)^2}{12}\\)</td>"), html);
        assertTrue(html.contains("<pre><code>P(A|B) = P(AB)/P(B)</code></pre>"), html);

        String legacy = "<h2>第一章</h2><article class=\"topic\"><h3>点</h3><p>内容</p></article>";
        assertEquals(legacy, MarkdownMathRenderer.toHtml(legacy));
    }

    @Test
    void stripMathRemovesDoubleClosingBracesInsideLatexButKeepsPlaceholders() {
        String html = "<p>公式 \\(\\frac{\\binom{M}{k}}{\\binom{N}{n}}\\) 正常 [S1]</p>";
        String stripped = MarkdownMathRenderer.stripMath(html);
        assertFalse(stripped.contains("}}"), stripped);

        String withPlaceholder = "<p>公式 \\(x=1\\) 和 {{TODO_FIELD}}</p>";
        assertTrue(MarkdownMathRenderer.stripMath(withPlaceholder).contains("{{TODO_FIELD}}"));
    }
}
