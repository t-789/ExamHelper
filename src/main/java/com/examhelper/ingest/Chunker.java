package com.examhelper.ingest;

import com.examhelper.ingest.TextExtractor.PageText;
import com.examhelper.util.Json;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 分块：一张幻灯片 / 一页 PDF = 一个 chunk；超长页按段落切分，仍保留原页码用于溯源。
 * 标题路径使用「章节/文件名」，既是学习线索也是知识地图的骨架。
 */
public final class Chunker {

    private static final int MAX_CHARS = 1400;
    private static final Set<String> STRONG = Set.of("定义", "定理", "公式", "证明", "必考", "重点", "性质");
    private static final Set<String> MEDIUM = Set.of("例题", "考点", "计算", "典型", "方法", "步骤", "习题");
    private static final Set<String> LOOKUP = Set.of("表", "附录", "参数", "对照");

    public record Draft(int locStart, int locEnd, String text, int estTokens,
                        String summary, String priority) {
    }

    private Chunker() {
    }

    public static List<Draft> chunk(List<PageText> pages) {
        List<Draft> drafts = new ArrayList<>();
        for (PageText p : pages) {
            String text = p.text().strip();
            if (text.length() < 10) {
                continue;
            }
            if (text.length() <= MAX_CHARS) {
                drafts.add(draft(p.no(), p.no(), text));
            } else {
                for (String part : split(text)) {
                    drafts.add(draft(p.no(), p.no(), part));
                }
            }
        }
        return drafts;
    }

    private static List<String> split(String text) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String line : text.split("\n")) {
            if (current.length() + line.length() + 1 > MAX_CHARS && current.length() > 200) {
                parts.add(current.toString().strip());
                current.setLength(0);
            }
            current.append(line).append('\n');
        }
        if (current.length() > 0) {
            parts.add(current.toString().strip());
        }
        return parts;
    }

    private static Draft draft(int start, int end, String text) {
        return new Draft(start, end, text, Json.estimateTokens(text.length()),
                summarize(text), priority(text));
    }

    /** 离线摘要：取首行标题 + 前若干有效句；配置 LLM 后可替换为 flash 摘要 */
    public static String summarize(String text) {
        String[] lines = text.split("\n");
        StringBuilder sb = new StringBuilder();
        String title = lines.length > 0 ? lines[0].strip() : "";
        if (title.length() > 60) {
            title = title.substring(0, 60);
        }
        sb.append(title);
        for (int i = 1; i < lines.length && sb.length() < 140; i++) {
            String line = lines[i].strip();
            if (line.length() > 6) {
                sb.append("；").append(line.length() > 40 ? line.substring(0, 40) : line);
            }
        }
        return sb.length() > 160 ? sb.substring(0, 160) : sb.toString();
    }

    public static String priority(String text) {
        for (String k : STRONG) {
            if (text.contains(k)) {
                return "必会";
            }
        }
        for (String k : MEDIUM) {
            if (text.contains(k)) {
                return "常考";
            }
        }
        for (String k : LOOKUP) {
            if (text.contains(k)) {
                return "查表定位";
            }
        }
        return "了解";
    }
}