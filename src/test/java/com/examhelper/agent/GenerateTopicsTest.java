package com.examhelper.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class GenerateTopicsTest {

    @Test
    void wrapsEachHeadingWithPriorityTopic() {
        String html = "<h2>第三章</h2>"
                + "<h3>戴维南定理</h3><p><span class=\"badge must\">必会</span>等效电源</p>"
                + "<h3>最大功率传输</h3><p><span class=\"badge often\">常考</span>条件</p>";

        String out = GenerateService.normalizeTopics(html);

        assertTrue(out.contains("<article class=\"topic\" data-priority=\"必会\">"));
        assertTrue(out.contains("<article class=\"topic\" data-priority=\"常考\">"));
        assertTrue(out.startsWith("<h2>第三章</h2>"));
        assertFalse(out.contains("<article class=\"topic\" data-priority=\"必会\">\n<h2>"));
    }

    @Test
    void fillsMissingPriorityOnExistingTopicContainers() {
        String article = "<article class=\"topic\">"
                + "<h3>戴维南定理</h3><p><span class=\"badge must\">必会</span>内容</p></article>";
        String div = "<div class='topic'><h3>最大功率</h3>"
                + "<p><span class='badge often'>常考</span>内容</p></div>";

        String out = GenerateService.normalizeTopics(article + div);

        assertTrue(out.contains("<article class=\"topic\" data-priority=\"必会\">"), out);
        assertTrue(out.contains("<div class='topic' data-priority=\"常考\">"), out);
    }

    @Test
    void replacesInvalidPriorityOnExistingTopic() {
        String html = "<article class=\"topic\" data-priority=\"重点\">"
                + "<h3>知识点</h3><p><span class=\"badge know\">了解</span>内容</p></article>";

        String out = GenerateService.normalizeTopics(html);

        assertTrue(out.contains("data-priority=\"了解\""), out);
        assertFalse(out.contains("data-priority=\"重点\""), out);
    }

    @Test
    void keepsAlreadyNormalizedTopicsUntouched() {
        String html = "<article class=\"topic\" data-priority=\"必会\">"
                + "<h3>知识点</h3><p>内容</p></article>";

        assertEquals(html, GenerateService.normalizeTopics(html));
    }

    @Test
    void fallsBackToUnderstandPriorityAndTextHints() {
        String html = "<h3>概念</h3><p>这是必会内容</p>";

        String out = GenerateService.normalizeTopics(html);

        assertTrue(out.contains("data-priority=\"必会\""));
        assertTrue(out.contains("</article>"));
    }

    @Test
    void leavesPlainTextWithoutHeadingsUnchanged() {
        assertEquals("<p>无知识点</p>", GenerateService.normalizeTopics("<p>无知识点</p>"));
    }
}