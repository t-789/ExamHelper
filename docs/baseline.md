# 改造前回归基线

- 记录时间：2026-11-11 10:46
- 执行目录：`project/`
- 命令：`mvn -B test`
- 结果：`Tests run: 11, Failures: 0, Errors: 0, Skipped: 0`，`BUILD SUCCESS`
- 构建产物版本：`examhelper-0.1.0`

| 测试类 | 用例数 | 覆盖点 |
|---|---|---|
| `ExtractionTest` | 4 | PDF 按页、PPTX 按张、DOCX 抽取、白名单 |
| `CleanerTest` | 3 | 页眉页脚、数字碎片、目录页与近似重复 |
| `KnowledgeMapTest` | 3 | 子目录归章、文件名归章、跳过/低文本过滤 |
| `EndToEndSmokeTest` | 1 | 建课 → 上传 zip → 解析 → 离线生成 → 出处链接 |

后续每个阶段完成后重新执行本命令，任何一项失败先修复再继续。