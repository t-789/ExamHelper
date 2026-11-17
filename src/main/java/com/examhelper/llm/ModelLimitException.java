package com.examhelper.llm;

public class ModelLimitException extends RuntimeException {

    private final String errorCode;

    public ModelLimitException(String errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    public String errorCode() {
        return errorCode;
    }
}