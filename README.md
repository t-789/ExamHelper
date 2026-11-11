# ExamHelper 原型（最小可用链路）

期末复习智能体：上传老师下发的课件 → 本地解析清洗分块 → 建立索引与知识地图 →
按章节循环生成复习指南 → 每个知识点标注原文出处 → 用 token 看板对比「全量输入」基线。

本目录是**可运行的原型**，优先保证核心链路跑通，不是最终交付版本。

## 已实现

| 环节 | 状态 | 说明 |
|---|---|---|
| 资料接入 | ✅ | 上传 zip（保留相对路径）或从服务器目录导入；白名单只收 pdf/ppt/pptx/doc/docx；忽略 `~$` 锁文件与隐藏文件，跳过项写入库并列出原因 |
| 解析 | ✅ | POI 读 `.pptx`（按张）与旧版 `.ppt`（HSLF）、`.docx`/`.doc`（按段落）；PDFBox 读 `.pdf`（按页） |
| 清洗 | ✅ | 去页眉页脚、纯数字/单字符碎片、页码变体、目录页；文件哈希去重 + 页级 SimHash 近似去重；指标入库 |
| 分块与知识地图 | ✅ | 一页/一张/一段 = 一个片段，保留定位类型；按相对路径推导章节树并做章节名归一 |
| 索引 | ✅ | `ChunkIndexer` 批量摘要（LLM 可用时调用 flash，否则规则摘要）；知识地图与考试蓝图落库、保留最近 3 版 |
| 检索 | ✅ | SQLite FTS5 `trigram`，查询词少于 3 字自动回退 `LIKE`；按预算与优先级打包 |
| 生成 | ✅ | ScopeParser 解析章节范围/深度/是否出题 → Planner 预算 → Writer 逐章生成；每章压缩为结构化 `section_memory`，只把摘要带入下一章 |
| 溯源 | ✅ | `CitationMap` 显式绑定槽位与 chunkId，重排/丢块/重试后零错位；未映射引用显示「来源缺失」 |
| Reviewer | ✅（规则版） | 校验引用编号是否存在、是否来自本章材料；只标记不重写；提供 `/review` 接口 |
| token 看板 | ✅ | 记录 `prompt_tokens` / `prompt_cache_hit_tokens` / `completion_tokens`、耗时；按 agent/章节聚合，对比双口径基线并计算节省率 |
| 离线降级 | ✅ | 未配置 API Key 时使用抽取式生成与规则索引，整条链路仍可演示 |
| 部署 | ✅ | Dockerfile、docker-compose、`.env.example`、`install.sh` 一键安装 |

## 快速开始

前置：JDK 21+、Maven 3.9+。

```bash
cd project
mvn spring-boot:run
# 浏览器打开 http://localhost:8080
```

或打包运行：

```bash
mvn -DskipTests package
java -jar target/examhelper-0.1.0.jar
```

> 本机 8080 可能被占用，可用 `SERVER_PORT=18080 java -jar ...` 换端口。

容器运行：

```bash
cp .env.example .env   # 填入 API Key（可留空，走离线模式）
docker compose up -d --build
# 或：./install.sh
```

### 使用步骤

1. **新建课程**，选择课程类型（硬核核心课 / 及格导向课 / 开卷查阅课）。
2. **导入资料**：上传 zip；或从服务器目录导入（默认 `../资料样例`）。
3. 查看**资料清单**与**知识地图**，可选**建立索引**（生成块摘要与三级地图）。
4. 输入需求（如「重点整理前两章，列出必考点和易错点」），生成后在任务页打开**复习指南**。
5. 在**token 看板**对比基线、缓存命中与实际消耗。

## 配置

全部可通过环境变量覆盖（见 `src/main/resources/application.yml`）：

| 变量 | 默认值 | 说明 |
|---|---|---|
| `SERVER_PORT` | `8080` | HTTP 端口 |
| `EXAMHELPER_DATA_DIR` | `./data` | SQLite 与生成结果目录 |
| `EXAMHELPER_IMPORT_ROOTS` | `../资料样例` | 允许导入的服务器目录，逗号分隔 |
| `EXAMHELPER_LLM_BASE_URL` | `https://api.deepseek.com/v1` | OpenAI 兼容地址 |
| `EXAMHELPER_LLM_API_KEY` | 空 | 为空时进入离线模式 |
| `EXAMHELPER_MODEL_FLASH` | `deepseek-flash` | 便宜档模型（索引） |
| `EXAMHELPER_MODEL_PRO` | `deepseek-v4-pro` | 强档模型（Writer） |
| `EXAMHELPER_LLM_MAX_RETRIES` | `3` | 429/5xx 指数退避重试次数 |
| `EXAMHELPER_INDEX_BATCH` | `20` | 每批索引块数 |
| `EXAMHELPER_PLAN_BUDGET` | `4000` | 每章材料 token 预算 |
| `EXAMHELPER_REVIEW_MAX_REWRITE` | `1` | 保留配置，当前规则版不重写 |
| `EXAMHELPER_QUOTA_ENABLED` | `false` | 额度开关（预留） |

## API 概览

```
GET    /api/health                        # 运行模式、模型与关键配置
GET    /api/import-roots                  # 可导入的服务器目录
GET    /api/courses                       # 课程列表
POST   /api/courses                       # {name, type}
DELETE /api/courses/{id}
GET    /api/courses/{id}/documents
PATCH  /api/courses/{id}/documents/{docId} # {role: LECTURE|EXAM|HOMEWORK|OTHER}
GET    /api/courses/{id}/stats
GET    /api/courses/{id}/map              # 规则章节概览
POST   /api/courses/{id}/index            # 建立索引（异步）
GET    /api/courses/{id}/index-status
GET    /api/courses/{id}/knowledge-map    # 章→节→知识点三级树
GET    /api/courses/{id}/exam-blueprint
GET    /api/courses/{id}/search?q=
POST   /api/courses/{id}/import
POST   /api/courses/{id}/upload
GET    /api/courses/{id}/import-status
POST   /api/courses/{id}/tasks
GET    /api/courses/{id}/tasks
GET    /api/courses/{id}/dashboard?basis=CLEAN|RAW
GET    /api/tasks/{id}                    # 状态、章节、token、计划、质检提示
GET    /api/tasks/{id}/tokens?basis=...
GET    /api/tasks/{id}/review
GET    /api/tasks/{id}/guide              # 自包含 HTML 复习指南
GET    /api/chunks/{id}
```

## 测试

```bash
mvn test
```

- `ExtractionTest`：PPTX 按张、PDF 按页、DOCX 段落与表格、白名单。
- `CleanerTest`：页眉页脚、数字碎片、页码变体、目录页、近似重复页。
- `KnowledgeMapTest`：子目录归章、文件名归章、跳过/低文本过滤。
- `SchemaMigrationTest`：v1→v2 迁移、备份、回填 `loc_kind`、幂等。
- `ScopeParserTest`：章节序号、章节名、前 n 章、区间、全部、出题、深度。
- `CitationMapTest` / `GuideCitationTest`：槽位映射、计划重排后出处不错位、未映射显示来源缺失。
- `MemoryCompressorTest` / `PromptBuilderTest`：记忆配额、固定前缀一致、材料不跨章混入。
- `TokenMathTest`：合计、缓存命中率、节省率与除零。
- `EndToEndSmokeTest`：建课 → 上传 zip → 解析 → 离线生成 → 校验指南出处。

当前共 **36** 个用例通过。

## 原型边界

- 不做 OCR：扫描版 PDF 只标记「需 OCR」，不提取文字。
- 块索引的 LLM 路径有 stub 测试底座，但未接真实 Key 实测；离线路径完整可用。
- Reviewer 目前为规则版：只检查引用编号，不调用 LLM 复核，不自动打回重写。
- 邀请码与每日额度、真实用户反馈、PPT/视频尚未实现。
- 知识地图展示与索引进度已接入前端；取消/重试、时间线等运维功能待补。
- 离线模式是抽取式摘要，仅用于保证演示链路可跑，效果不等同于真实 LLM 生成。