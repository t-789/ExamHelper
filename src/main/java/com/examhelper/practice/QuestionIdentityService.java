package com.examhelper.practice;

import java.text.Normalizer;
import java.util.Locale;

public final class QuestionIdentityService {

    public String exactKey(String stem) {
        return normalize(stem);
    }

    public String nearFingerprint(String stem) {
        return normalize(stem);
    }

    private static String normalize(String stem) {
        String value = stem == null ? "" : Normalizer.normalize(stem, Normalizer.Form.NFKC);
        value = QuestionUnitExtractor.numberPrefix(value).strip();
        value = value.replaceAll("\\s+", "").replaceAll("[，。；：、,.!?！？；：\\s]", "")
                .toLowerCase(Locale.ROOT);
        return value;
    }
}