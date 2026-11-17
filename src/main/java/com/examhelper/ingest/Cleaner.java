package com.examhelper.ingest;

import com.examhelper.ingest.TextExtractor.PageText;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 本地清洗（零成本）：去页眉页脚、纯数字/单字符碎片、目录页，并做页级近似去重。
 * 目的是降低噪声与后续输入 token，所有丢弃都只影响正文，不改页码。
 */
public final class Cleaner {

    private static final Pattern NUMERIC_ONLY = Pattern.compile("^[\\d\\s.,:;%/()\\[\\]【】、，。·—\\-+*=<>|]+$");
    private static final Pattern DOT_LEADER = Pattern.compile(".*(\\.{4,}|…{2,}|·{4,}).*");
    private static final Pattern PAGE_NUMBER = Pattern.compile(
            "^(第\\s*\\d+\\s*页(\\s*(共|/)\\s*\\d+\\s*页)?|\\d+\\s*/\\s*\\d+"
                    + "|page\\s*\\d+(\\s*(of|/)\\s*\\d+)?)$",
            Pattern.CASE_INSENSITIVE);

    public record Result(List<PageText> pages, int rawChars, int cleanChars,
                         int lowTextPages, int duplicatePages, int headerFooterLines) {
    }

    private Cleaner() {
    }

    public static Result clean(List<PageText> pages) {
        int rawChars = pages.stream().mapToInt(p -> p.text().length()).sum();
        List<PageText> normalized = new ArrayList<>();
        for (PageText page : pages) {
            normalized.add(new PageText(page.no(), SymbolFontNormalizer.normalize(page.text())));
        }
        pages = normalized;
        int total = pages.size();

        // 1. 统计跨页高频短行，视为页眉页脚
        Map<String, Integer> freq = new HashMap<>();
        for (PageText p : pages) {
            Set<String> seen = new HashSet<>();
            for (String line : p.text().split("\n")) {
                String key = normalize(line);
                if (!key.isEmpty() && key.length() <= 40 && seen.add(key)) {
                    freq.merge(key, 1, Integer::sum);
                }
            }
        }
        int threshold = Math.max(3, (int) Math.ceil(total * 0.5));
        Set<String> boilerplate = new HashSet<>();
        freq.forEach((k, v) -> {
            if (v >= threshold) {
                boilerplate.add(k);
            }
        });

        // 2. 逐页清洗
        List<PageText> kept = new ArrayList<>();
        int lowTextPages = 0;
        int droppedLines = 0;
        for (PageText page : pages) {
            List<String> lines = new ArrayList<>();
            for (String raw : page.text().split("\n")) {
                String line = raw.strip();
                if (line.isEmpty()) {
                    continue;
                }
                String key = normalize(line);
                if (boilerplate.contains(key)) {
                    droppedLines++;
                    continue;
                }
                if (isNoise(line)) {
                    droppedLines++;
                    continue;
                }
                lines.add(line);
            }
            String text = String.join("\n", lines);
            if (isTocPage(text)) {
                text = "";
            }
            if (text.length() < 20) {
                lowTextPages++;
            }
            kept.add(new PageText(page.no(), text));
        }

        // 3. 页级近似去重（SimHash，Hamming <= 3）
        List<PageText> deduped = new ArrayList<>();
        List<Long> keptHashes = new ArrayList<>();
        int dup = 0;
        for (PageText p : kept) {
            if (p.text().length() < 20) {
                deduped.add(p);
                continue;
            }
            long hash = simhash(p.text());
            boolean near = false;
            for (long h : keptHashes) {
                if (Long.bitCount(h ^ hash) <= 3) {
                    near = true;
                    break;
                }
            }
            if (near) {
                dup++;
                deduped.add(new PageText(p.no(), ""));
            } else {
                keptHashes.add(hash);
                deduped.add(p);
            }
        }

        int cleanChars = deduped.stream().mapToInt(p -> p.text().length()).sum();
        return new Result(deduped, rawChars, cleanChars, lowTextPages, dup, droppedLines);
    }

    private static boolean isNoise(String line) {
        String compact = line.replaceAll("\\s+", "");
        if (compact.length() <= 1) {
            return true;
        }
        if (PAGE_NUMBER.matcher(line.strip()).matches()) {
            return true;
        }
        // 纯数字/纯符号碎片（PPT 图示里的 0 1 2 ...）
        return NUMERIC_ONLY.matcher(line).matches();
    }

    private static boolean isTocPage(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        if (!lower.contains("目录") && !lower.contains("contents") && !lower.contains("content")) {
            return false;
        }
        long leaderLines = text.lines().filter(l -> DOT_LEADER.matcher(l).matches()).count();
        return leaderLines >= 3;
    }

    private static String normalize(String line) {
        return line.replaceAll("\\s+", "").strip();
    }

    static long simhash(String text) {
        String compact = text.replaceAll("\\s+", "");
        int[] votes = new int[64];
        if (compact.length() < 12) {
            long h = fnv1a(compact);
            for (int i = 0; i < 64; i++) {
                votes[i] += ((h >>> i) & 1) == 1 ? 1 : -1;
            }
        } else {
            int step = Math.max(1, compact.length() / 2000);
            for (int i = 0; i + 2 < compact.length(); i += step) {
                long h = fnv1a(compact.substring(i, i + 3));
                for (int b = 0; b < 64; b++) {
                    votes[b] += ((h >>> b) & 1) == 1 ? 1 : -1;
                }
            }
        }
        long out = 0;
        for (int i = 0; i < 64; i++) {
            if (votes[i] > 0) {
                out |= 1L << i;
            }
        }
        return out;
    }

    private static long fnv1a(String s) {
        long hash = 0xcbf29ce484222325L;
        for (int i = 0; i < s.length(); i++) {
            hash ^= s.charAt(i);
            hash *= 0x100000001b3L;
        }
        return hash;
    }
}