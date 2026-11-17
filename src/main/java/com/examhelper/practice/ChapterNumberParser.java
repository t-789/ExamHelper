package com.examhelper.practice;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ChapterNumberParser {

    private static final Pattern NUMBER = Pattern.compile(
            "(?:第\\s*|chap\\s*|chapter\\s*)([0-9]{1,3}|[一二三四五六七八九十百两]+)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern LEADING = Pattern.compile("^\\s*([0-9]{1,3})[.、\\s]");

    public int parse(String name) {
        String value = name == null ? "" : name;
        Matcher matcher = NUMBER.matcher(value);
        if (matcher.find()) {
            return QuestionUnitExtractor.number(matcher.group(1));
        }
        matcher = LEADING.matcher(value);
        if (matcher.find()) {
            return QuestionUnitExtractor.number(matcher.group(1));
        }
        return 0;
    }

    public Set<Integer> declared(String text) {
        Set<Integer> numbers = new LinkedHashSet<>();
        Matcher matcher = NUMBER.matcher(text == null ? "" : text);
        while (matcher.find()) {
            int value = QuestionUnitExtractor.number(matcher.group(1));
            if (value > 0) {
                numbers.add(value);
            }
        }
        return numbers;
    }
}