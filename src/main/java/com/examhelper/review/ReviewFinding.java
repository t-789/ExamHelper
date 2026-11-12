package com.examhelper.review;

/** 一条质检结论。severity 只取 FATAL / WARNING；source 只取 RULE / LLM。 */
public record ReviewFinding(String rule, String severity, String slot, String message,
                            String source) {

    public static final String FATAL = "FATAL";
    public static final String WARNING = "WARNING";
    public static final String RULE = "RULE";
    public static final String LLM = "LLM";

    public static ReviewFinding rule(String rule, String severity, String slot, String message) {
        return new ReviewFinding(rule, severity, slot, message, RULE);
    }

    public boolean fatal() {
        return FATAL.equals(severity);
    }

    /** 用于判断重写前后是否为同一问题：规则 + 槽位；无槽位的规则退化为规则 + 消息。 */
    public String identity() {
        return rule + "|" + (slot == null || slot.isBlank() ? message : slot);
    }
}