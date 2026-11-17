package com.examhelper.practice;

import com.examhelper.model.Models.ChunkRow;
import com.examhelper.model.Models.QuestionLocation;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class QuestionUnitExtractor {

    private static final Pattern BOUNDARY = Pattern.compile(
            "(?m)^[ \\t]*(?:第[ \\t]*[0-9一二三四五六七八九十百]+[ \\t]*题[ \\t]*[.、．:：]?|"
                    + "[0-9]{1,3}[ \\t]*[.、．)）]|"
                    + "[（(][ \\t]*[0-9]{1,3}[ \\t]*[）)]|"
                    + "Q(?:uestion)?[ \\t]*[0-9]{1,5}[ \\t]*[.、．:：)]?)");
    private static final Pattern ANSWER = Pattern.compile(
            "(?m)^[ \\t]*(?:参考)?答案[ \\t]*[:：]?");
    private static final Pattern ANALYSIS = Pattern.compile(
            "(?m)^[ \\t]*(?:解析|解答|说明)[ \\t]*[:：]?");
    private static final Pattern CHAPTER = Pattern.compile(
            "第\\s*([0-9]{1,3}|[一二三四五六七八九十百]+)\\s*章");
    private static final Pattern NUMBER_PREFIX = Pattern.compile(
            "^[ \\t]*(?:第[ \\t]*[0-9一二三四五六七八九十百]+[ \\t]*题|"
                    + "[0-9]{1,3}[ \\t]*[.、．)）]|[（(][ \\t]*[0-9]{1,3}[ \\t]*[）)]|"
                    + "Q(?:uestion)?[ \\t]*[0-9]{1,5}[ \\t]*[.、．:：)]?)",
            Pattern.CASE_INSENSITIVE);

    public record Part(String chunkId, int partOrdinal, int charStart, int charEnd,
                       String locKind, int locStart, int locEnd) {
    }

    public record Draft(String stem, String fullText, String answerText, String analysisText,
                        List<Integer> chapterNumbers, List<QuestionLocation> locations) {
        public Draft {
            chapterNumbers = chapterNumbers == null ? List.of() : List.copyOf(chapterNumbers);
            locations = locations == null ? List.of() : List.copyOf(locations);
        }
    }

    public List<Draft> extract(List<ChunkRow> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return List.of();
        }
        List<Segment> segments = segments(chunks);
        if (segments.isEmpty()) {
            return List.of();
        }
        String text = segments.stream().map(Segment::text)
                .collect(java.util.stream.Collectors.joining("\n"));
        if (segments.size() > 1) {
            rebuildOffsets(segments, chunks);
        }
        List<Boundary> boundaries = new ArrayList<>();
        Matcher matcher = BOUNDARY.matcher(text);
        while (matcher.find()) {
            boundaries.add(new Boundary(matcher.start(), matcher.end()));
        }
        List<Draft> result = new ArrayList<>();
        for (int i = 0; i < boundaries.size(); i++) {
            int start = boundaries.get(i).start();
            int end = i + 1 < boundaries.size() ? boundaries.get(i + 1).start() : text.length();
            String raw = text.substring(start, end).strip();
            if (isPreamble(raw) || isAnswerOnly(raw)) {
                continue;
            }
            int answerAt = find(raw, ANSWER);
            int analysisAt = find(raw, ANALYSIS);
            int stemEnd = firstPositive(answerAt, analysisAt, raw.length());
            String stem = raw.substring(0, stemEnd).strip();
            if (stem.isBlank()) {
                continue;
            }
            String answer = answerAt < 0 ? null
                    : raw.substring(answerAt, analysisAt > answerAt ? analysisAt : raw.length())
                    .replaceFirst("(?m)^[ \\t]*(?:参考)?答案[ \\t]*[:：]?", "").strip();
            String analysis = analysisAt < 0 ? null
                    : raw.substring(analysisAt)
                    .replaceFirst("(?m)^[ \\t]*(?:解析|解答|说明)[ \\t]*[:：]?", "").strip();
            if (answer != null && answer.isBlank()) {
                answer = null;
            }
            if (analysis != null && analysis.isBlank()) {
                analysis = null;
            }
            List<QuestionLocation> locations = locate(segments, start, end);
            if (locations.isEmpty()) {
                continue;
            }
            result.add(new Draft(stem, raw, answer, analysis, chapters(stem), locations));
        }
        return result;
    }

    private static List<Segment> segments(List<ChunkRow> chunks) {
        List<Segment> segments = new ArrayList<>();
        int cursor = 0;
        for (ChunkRow chunk : chunks) {
            String text = chunk.text() == null ? "" : chunk.text();
            if (text.isBlank()) {
                continue;
            }
            segments.add(new Segment(chunk, text, cursor, cursor + text.length()));
            cursor += text.length() + 1;
        }
        return segments;
    }

    private static void rebuildOffsets(List<Segment> segments, List<ChunkRow> chunks) {
        int cursor = 0;
        for (Segment segment : segments) {
            segment.start = cursor;
            segment.end = cursor + segment.text.length();
            cursor = segment.end + 1;
        }
        if (chunks.size() != segments.size()) {
            int index = 0;
            for (Segment segment : segments) {
                while (index < chunks.size() && !chunks.get(index).id().equals(segment.chunk.id())) {
                    index++;
                }
                if (index >= chunks.size()) {
                    break;
                }
                index++;
            }
        }
    }

    private static int find(String text, Pattern pattern) {
        Matcher matcher = pattern.matcher(text);
        return matcher.find() ? matcher.start() : -1;
    }

    private static int firstPositive(int a, int b, int fallback) {
        if (a >= 0 && b >= 0) {
            return Math.min(a, b);
        }
        return a >= 0 ? a : (b >= 0 ? b : fallback);
    }

    private static boolean isPreamble(String text) {
        String stripped = NUMBER_PREFIX.matcher(text).replaceFirst("").strip();
        return stripped.isBlank();
    }

    private static boolean isAnswerOnly(String text) {
        String stripped = NUMBER_PREFIX.matcher(text).replaceFirst("").strip();
        return stripped.matches("^(?:参考)?答案[\\s\\S]*")
                || stripped.matches("^(?:解析|评分细则|评分标准)[\\s\\S]*");
    }

    private static List<QuestionLocation> locate(List<Segment> segments, int start, int end) {
        List<QuestionLocation> locations = new ArrayList<>();
        int ordinal = 0;
        for (Segment segment : segments) {
            int from = Math.max(start, segment.start);
            int to = Math.min(end, segment.end);
            if (from >= to) {
                continue;
            }
            locations.add(new QuestionLocation(segment.chunk.id(), ordinal++,
                    from - segment.start, to - segment.start, segment.chunk.locKind(),
                    segment.chunk.locStart(), segment.chunk.locEnd()));
        }
        return locations;
    }

    private static List<Integer> chapters(String stem) {
        Set<Integer> values = new LinkedHashSet<>();
        Matcher matcher = CHAPTER.matcher(stem);
        while (matcher.find()) {
            int value = number(matcher.group(1));
            if (value > 0) {
                values.add(value);
            }
        }
        return List.copyOf(values);
    }

    static String numberPrefix(String value) {
        return NUMBER_PREFIX.matcher(value == null ? "" : value).replaceFirst("");
    }

    static int number(String value) {
        String text = value == null ? "" : value.strip();
        if (text.matches("[0-9]+")) {
            try {
                return Integer.parseInt(text);
            } catch (NumberFormatException e) {
                return 0;
            }
        }
        int total = 0;
        int current = 0;
        for (char c : text.replace('两', '二').toCharArray()) {
            int digit = "零一二三四五六七八九".indexOf(c);
            if (digit >= 0) {
                current = digit;
            } else if (c == '十') {
                total += (current == 0 ? 1 : current) * 10;
                current = 0;
            } else if (c == '百') {
                total += (current == 0 ? 1 : current) * 100;
                current = 0;
            }
        }
        return total + current;
    }

    private record Boundary(int start, int end) {
    }

    private static final class Segment {
        private final ChunkRow chunk;
        private final String text;
        private int start;
        private int end;

        private Segment(ChunkRow chunk, String text, int start, int end) {
            this.chunk = chunk;
            this.text = text;
            this.start = start;
            this.end = end;
        }

        private String text() {
            return text;
        }
    }
}