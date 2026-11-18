package com.examhelper.llm;

/** 接口已成功返回，但 Writer 输出无法作为章节读取；与网络错误、输出截断区分。 */
public class ModelOutputException extends IllegalArgumentException {

    public ModelOutputException(Throwable cause) {
        super("模型返回的章节格式无效，自动修正后仍无法解析；请重试。已完成章节仍可阅读。", cause);
    }
}
