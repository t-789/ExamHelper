package com.examhelper.practice;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public final class ChapterNameMatcher {

    private static final Set<String> GENERIC = Set.of(
            "本章", "课程", "复习", "基础", "概述", "简介", "知识", "方法", "问题", "内容", "重点");

    public List<String> matchedTerms(String chapterName, String... texts) {
        String normalizedChapter = normalize(chapterName);
        if (normalizedChapter.length() < 2) {
            return List.of();
        }
        List<String> terms = new ArrayList<>();
        for (String term : candidates(chapterName)) {
            if (term.length() < 2 || GENERIC.contains(term)) {
                continue;
            }
            for (String text : texts) {
                if (normalize(text).contains(normalize(term))) {
                    terms.add(term);
                    break;
                }
            }
        }
        return List.copyOf(new LinkedHashSet<>(terms));
    }

    private static List<String> candidates(String chapterName) {
        String value = chapterName == null ? "" : chapterName;
        value = value.replaceAll("(?i)^(?:第\\s*[0-9一二三四五六七八九十百两]+\\s*章|chap\\s*\\d+|chapter\\s*\\d+)", "")
                .replaceAll("[（(].*?[）)]", "");
        List<String> result = new ArrayList<>();
        for (String part : value.split("[\\s，,、：:·\\-]+")) {
            String clean = normalize(part);
            if (!clean.isBlank()) {
                result.add(clean);
            }
        }
        return result;
    }

    private static String normalize(String value) {
        return value == null ? "" : value.toLowerCase(java.util.Locale.ROOT)
                .replaceAll("\\s+", "").replaceAll("[，。；：、,.!?！？；：\\-]", "");
    }
}