# ExamHelper（期末复习智能体）

面向大学课程资料的 AI 复习助手：上传老师下发的课件与试卷（PPT / PDF / Word，支持 ZIP 打包上传），系统一次性解析清洗并建立知识索引，再按**指定章节与题量**生成**带原文出处**的交互式 HTML 复习指南与练习题，并完整记录每次 LLM 调用的 Token 消耗。

## 核心特点

- **按章节上下文控制**：避免把整门课的课件一次性塞进上下文导致贵、慢、噪声大。按章节循环或并发生成，跨章仅传递结构化的 `section_memory` 摘要。
- **原文页码/张号溯源**：通过 `CitationMap` 显式绑定槽位与文档块，生成的每个知识点都支持一键展开查看原文件的具体页码/张号与摘录，导出的独立 HTML 指南同样保留完整出处弹窗。
- **可度量的 Token 看板**：直接对接 OpenAI 兼容接口（保留 `prompt_cache_hit_tokens` 等原始字段），按 Agent / 章节统计 Token 消耗与耗时。
- **开箱即用的交互式学习**：生成的自包含 HTML 复习指南内置目录、全文搜索、优先级筛选（必会 / 常考 / 了解 / 查表定位）、知识点掌握度打卡、自测模式与 PDF 打印导出。
- **（2026-12-9更新）双语支持（页面右上角切换）、AI 透明性与学术诚信说明**

主流程：

```text
新建课程 → 上传 ZIP → 检查资料与分类 → 建立索引 → 选择章节与题量 → 生成 → 阅读、核对出处、打卡自测与下载
```

## 技术栈

| 层级     | 技术选型                                                                         |
| ------ | ---------------------------------------------------------------------------- |
| 后端     | Java 21 + Spring Boot 3.4（单体 JAR）                                            |
| 前端     | 原生 HTML / CSS / ES Modules（内置静态资源，无前端构建依赖）                                   |
| 文档解析   | Apache POI 5.3（`.ppt`/`.pptx`/`.doc`/`.docx`）+ Apache PDFBox 3.0（`.pdf`）     |
| 存储与检索  | SQLite（`sqlite-jdbc`）+ FTS5 `trigram` 中文全文检索（短词自动回退 `LIKE`）                  |
| LLM 调用 | JDK `HttpClient` 直连 OpenAI 兼容接口（默认适配 DeepSeek，provider / base_url / 模型名均可配置） |
| 部署     | 多阶段 `Dockerfile` + Docker Compose + 一键脚本 `install.sh`                        |

## 功能概览

| 模块                  | 说明                                                                                                          |
| ------------------- | ----------------------------------------------------------------------------------------------------------- |
| **资料接入与清洗**         | 支持分片上传 ZIP（保留相对路径）或从服务器只读目录导入；白名单仅处理 `pdf/ppt/pptx/doc/docx`，自动忽略锁文件与隐藏文件并记录跳过原因；去页眉页脚、页码碎片与近似重复页，低文本页自动标记。 |
| **章节地图与索引**         | 自动识别 `第3章`、`chap3`、`3-1 引言` 等命名并归并为逻辑章；支持多课程/分批并行索引，产出块摘要、知识地图与考试蓝图（生成前要求索引 `DONE`）。                        |
| **计划预览与范围门禁**       | 按教学章节目录提交生成范围，提交前经 `/plan/preview` 校验深度、题量、资料缺口与规则冲突；所选章节无可用资料时明确报错，不静默回退全课程。                               |
| **按章生成与断点续跑**       | 支持章节并发生成与前缀缓存错峰预热；每章落库后立即重组装指南，运行中或中途失败均保留已完成章节；失败或部分完成任务支持一键「继续生成」，跳过已保存章节并恢复跨章记忆。                         |
| **真题题库与 AI 兜底**     | 独立索引历年真题/作业题目单元，按章节匹配结构化配题；题库不足时自动启用 AI 兜底出题。                                                               |
| **双通道质检（Reviewer）** | 规则 R1–R6 + LLM 逐章复核，仅致命问题触发重写，重写次数按任务级累计封顶。                                                                 |
| **多用户、认证与额度**       | 支持自由注册（可切换邀请码模式）、PBKDF2 加盐哈希、服务端会话 Cookie、登录失败锁定、用户/服务器双日 Token 额度闸门与管理员后台；新用户注册可自动赠送示例课程。                  |

## 快速开始

### 方式一：Docker 一键部署（推荐）

前置要求：已安装并启动 Docker Engine / Docker Desktop、Docker Compose 插件与 `curl`（无需本机安装 Java / Maven）。

```bash
./install.sh
```

首次运行脚本会自动从 `.env.example` 生成 `.env`，并交互式引导填写 `EXAMHELPER_LLM_API_KEY`（可留空，但索引/生成将不可用）和管理员初始密码 `EXAMHELPER_ADMIN_PASSWORD`（至少 8 位），随后在镜像内完成 Maven 构建并启动容器。

启动成功后访问：`http://localhost:8080/`

- 修改宿主机端口：在 `.env` 中设置 `SERVER_PORT=18080`（容器内固定监听 `8080`）。
- 停止服务：`docker compose down`（数据持久化在 `./data/`，不会丢失）。
- 更新代码后重启：重新执行 `./install.sh` 或 `docker compose up -d --build`。

### 方式二：本地 Maven 运行

前置要求：JDK 21+、Maven 3.9+。

```bash
cp .env.example .env
# 编辑 .env，填入 EXAMHELPER_LLM_API_KEY 与 EXAMHELPER_ADMIN_PASSWORD

mvn spring-boot:run
# 浏览器打开 http://localhost:8080
```

打包为可执行 JAR：

```bash
mvn -DskipTests package
java -jar target/examhelper-0.1.0.jar
# 更换端口：SERVER_PORT=18080 java -jar target/examhelper-0.1.0.jar
```

### 使用步骤

1. **新建课程**：选择课程类型（硬核核心课 / 及格导向课 / 开卷查阅课）。
2. **上传资料**：将课件、讲义、真题打包为 ZIP 上传，或从配置的服务器只读目录导入。
3. **检查资料**：确认讲义 / 真题 / 作业分类，查看被跳过或低文本扫描件的原因说明。
4. **建立索引**：点击建立索引，等待状态变为 `DONE`。
5. **配置并生成**：勾选目标章节、选择内容深度与练习总题量（`0` 表示不配题），确认预览计划后启动生成。
6. **阅读与复用**：生成过程中即可预览/下载已完成章节；指南支持搜索、按优先级筛选、点击出处查看原文、打卡自测与打印导出 PDF。同课程再次生成直接复用已有索引。

## 环境变量配置

全部配置均可通过 `.env` 或系统环境变量覆盖（完整默认值见 `src/main/resources/application.yml` 与 `.env.example`）。修改后需重启应用生效。

### 基础与存储

| 变量                                           | 默认值                                       | 说明                                       |
| -------------------------------------------- | ----------------------------------------- | ---------------------------------------- |
| `SERVER_PORT`                                | `8080`                                    | HTTP 端口（Docker 模式下仅决定宿主机映射端口，容器内固定 8080） |
| `EXAMHELPER_DATA_DIR`                        | `./data`                                  | SQLite 数据库与生成指南输出目录                      |
| `EXAMHELPER_IMPORT_ROOTS`                    | `./materials`（Docker 默认 `/app/materials`） | 允许从服务器导入的只读目录，多个路径以逗号分隔                  |
| `EXAMHELPER_UPLOAD_CHUNK_SIZE`               | `8MB`                                     | 分片上传单片大小（允许 `1`～`16 MiB`）                |
| `EXAMHELPER_UPLOAD_SESSION_TTL_HOURS`        | `24`                                      | 未完成上传会话过期时间（小时）                          |
| `EXAMHELPER_UPLOAD_CLEANUP_INTERVAL_MINUTES` | `60`                                      | 过期上传会话清理间隔（分钟）                           |

### LLM 与模型调用

| 变量                                | 默认值                           | 说明                                                |
| --------------------------------- | ----------------------------- | ------------------------------------------------- |
| `EXAMHELPER_LLM_BASE_URL`         | `https://api.deepseek.com/v1` | OpenAI 兼容接口地址                                     |
| `EXAMHELPER_LLM_API_KEY`          | 空                             | API Key；为空时索引与生成接口返回 `503`                        |
| `EXAMHELPER_MODEL_FLASH`          | `deepseek-flash`              | 轻量/便宜档模型（用于索引摘要、复核）                               |
| `EXAMHELPER_MODEL_PRO`            | `deepseek-v4-pro`             | 强档模型（用于章节内容生成）                                    |
| `EXAMHELPER_LLM_TIMEOUT`          | `180`                         | 单次 LLM 请求超时（秒）                                    |
| `EXAMHELPER_LLM_MAX_RETRIES`      | `3`                           | 网络错误 / 429 / 5xx 重试次数；`4xx` 与输出超限不原样重试            |
| `EXAMHELPER_LLM_THINKING`         | `auto`                        | 思考模式控制：`auto` / `enabled` / `disabled` / `omit`   |
| `EXAMHELPER_LLM_REASONING_EFFORT` | `low`                         | 思考强度：`low` / `high` / `max` / `disabled` / `omit` |
| `EXAMHELPER_LLM_MOCK`             | `false`                       | 离线 Mock 开关，仅用于本地测试                                |

> **关于输出长度限制**：Indexer、Writer、Reviewer 均不强制发送 `max_tokens` / `max_completion_tokens`，单次输出上限由模型服务端默认策略决定；若返回 `finish_reason=length`，系统记录 `MODEL_OUTPUT_LIMIT` 并保留已完成章节。

### 索引、生成与质检

| 变量                                     | 默认值        | 说明                                    |
| -------------------------------------- | ---------- | ------------------------------------- |
| `EXAMHELPER_INDEX_BATCH`               | `20`       | 每批索引的文档块数                             |
| `EXAMHELPER_INDEX_CONCURRENCY`         | `3`        | 全局并行索引任务上限                            |
| `EXAMHELPER_INDEX_BATCH_CONCURRENCY`   | `4`        | 单课程分批索引的 LLM 并发数                      |
| `EXAMHELPER_INDEX_LLM`                 | `auto`     | 有 Key 时调用轻量模型生成摘要                     |
| `EXAMHELPER_PLAN_BUDGET`               | `10000`    | 每章检索材料的打包 Token 目标（非计费额度）             |
| `EXAMHELPER_PLAN_DEPTH`                | `standard` | 默认生成深度（`brief` / `standard` / `deep`） |
| `EXAMHELPER_RETRIEVE_MAX_CHUNKS`       | `24`       | 标准深度下每章最大检索块数（`brief` 减半、`deep` 加倍）   |
| `EXAMHELPER_WRITE_CHAPTER_CONCURRENCY` | `4`        | 单任务章节并发生成数                            |
| `EXAMHELPER_WRITE_CACHE_WARMUP_MS`     | `1500`     | 并发冷启动错峰预热前缀缓存（毫秒，`0` 为关闭）             |
| `EXAMHELPER_REVIEW_LLM`                | `true`     | 是否开启逐章 LLM 语义复核（`false` 仅运行规则质检）      |
| `EXAMHELPER_REVIEW_ASYNC`              | `true`     | 质检是否异步执行                              |
| `EXAMHELPER_REVIEW_MAX_REWRITE`        | `1`        | 任务级累计最大重写次数                           |
| `EXAMHELPER_REVIEW_MAX_HTML_CHARS`     | `24000`    | 质检送审 HTML 字符上限                        |
| `EXAMHELPER_REVIEW_CONTEXT_CHARS`      | `400`      | 复核时每条引用材料的摘录长度                        |
| `EXAMHELPER_REVIEW_THINKING`           | `disabled` | 质检阶段的思考模式配置                           |
| `EXAMHELPER_REVIEW_SEVERE_RULES`       | 空          | 需升级为致命项的规则列表（逗号分隔）                    |

### 认证、用户与额度

| 变量                                    | 默认值       | 说明                                            |
| ------------------------------------- | --------- | --------------------------------------------- |
| `EXAMHELPER_AUTH_ENABLED`             | `true`    | 鉴权开关；关闭后退化为匿名访问（仅限本地调试）                       |
| `EXAMHELPER_INVITE_REQUIRED`          | `false`   | 注册是否强制要求邀请码（默认开放自由注册）                         |
| `EXAMHELPER_DEMO_ENABLED`             | `true`    | 新用户注册时是否自动赠送预置示例课程（零 Token 消耗）                |
| `EXAMHELPER_ADMIN_USERNAME`           | `admin`   | 管理员用户名                                        |
| `EXAMHELPER_ADMIN_PASSWORD`           | 空         | 管理员初始密码；为空则启动时不创建管理员账号                        |
| `EXAMHELPER_SESSION_TTL_HOURS`        | `168`     | 会话有效期（小时）                                     |
| `EXAMHELPER_LOGIN_MAX_FAILURES`       | `5`       | 连续登录失败锁定阈值                                    |
| `EXAMHELPER_LOGIN_LOCK_MINUTES`       | `15`      | 登录锁定时长（分钟）                                    |
| `EXAMHELPER_PBKDF2_ITERATIONS`        | `120000`  | 密码哈希迭代次数（最低 100,000）                          |
| `EXAMHELPER_COOKIE_SECURE`            | `false`   | HTTPS 部署时设为 `true`                            |
| `EXAMHELPER_CSRF_ENABLED`             | `true`    | 写接口要求 `X-Requested-With: XMLHttpRequest`      |
| `EXAMHELPER_QUOTA_ENABLED`            | `true`    | 每日额度门禁开关；关闭时只计量不拦截                            |
| `EXAMHELPER_DAILY_TOKEN_LIMIT`        | `200000`  | 单用户默认每日 Token 额度（`.env.example` 示例为 `500000`） |
| `EXAMHELPER_SERVER_DAILY_TOKEN_LIMIT` | `2000000` | 服务器每日总 Token 额度（`.env.example` 示例为 `5000000`） |
| `EXAMHELPER_QUOTA_MIN_REQUIRED`       | `200`     | 启动索引或生成任务前的最小剩余额度                             |

## 云服务器部署参考

1. **国内服务器 Maven 加速构建**：
   ```bash
   docker compose build --build-arg MAVEN_MIRROR_URL=https://maven.aliyun.com/repository/public
   docker compose up -d
   ```
2. **本地 Apple Silicon 交叉构建并导出至 x86_64 服务器**：
   ```bash
   docker buildx build --platform linux/amd64 -t examhelper:0.1.0 --load .
   docker save examhelper:0.1.0 | gzip > examhelper-amd64.tar.gz
   # 上传至服务器后：
   docker load < examhelper-amd64.tar.gz && docker compose up -d --no-build
   ```
3. **数据备份与迁移**：运行数据全部保存在 `./data/`（包含 `examhelper.db` 与 `output/`），备份或迁移时直接拷贝该目录即可。

## API 概览

```text
GET    /api/health
POST   /api/auth/register | /api/auth/login | /api/auth/logout | /api/auth/logout-all
GET    /api/auth/me | /api/me/quota
GET    /api/courses | POST /api/courses | DELETE /api/courses/{id}
GET    /api/courses/{id}/documents
PATCH  /api/courses/{id}/documents/{docId}      # {role: LECTURE|EXAM|HOMEWORK|OTHER}
GET    /api/courses/{id}/stats | /map | /knowledge-map | /exam-blueprint | /review-chapters
POST   /api/courses/{id}/index                  # 建立索引（异步）
GET    /api/courses/{id}/index-status
GET    /api/courses/{id}/search?q=
POST   /api/courses/{id}/upload | /import
GET    /api/courses/{id}/import-status
POST   /api/courses/{id}/plan/preview           # 预览章节/题量/资料缺口，不落库不扣额度
POST   /api/courses/{id}/tasks                  # {request, chapters?, depth?, practiceTotal?}
GET    /api/courses/{id}/tasks
GET    /api/tasks/{id}                          # 状态、章节、token、计划
DELETE /api/tasks/{id}                          # 仅已结束历史任务；不退还 token
POST   /api/tasks/{id}/cancel
POST   /api/tasks/{id}/retry                    # FAILED/PARTIAL 按原计划继续，已保存章节不重算
GET    /api/tasks/{id}/tokens | /review | /guide
GET    /api/chunks/{id} | /api/question-units/{unitId}
GET    /api/admin/users | /api/admin/users/{id}
POST   /api/admin/users/{id}/quota/reset | /api/admin/invites
PUT    /api/admin/users/{id}/budget
PATCH  /api/admin/users/{id}/status | /api/admin/invites/{code}
GET    /api/admin/audit
```

> 除健康检查与登录/注册外，所有接口均需要有效会话；写接口需携带 `X-Requested-With: XMLHttpRequest`。

## 运行测试

```bash
# 后端单元测试（JUnit）
mvn test

# 前端单元测试（Node.js 内置 test runner）
cd src/main/resources/static
node --test tests/node-all.test.js
```

## 已知限制

- **不做 OCR**：纯图片扫描版 PDF 会被标记为低文本且不提取文字；出处抽屉展示的是抽取文本而非原页图片。
- **需要有效 API Key**：未配置可用 LLM Key 时不提供离线生成，索引与生成入口返回 `503`。
- **公式与图示密集页**：依赖文档抽取文本，若原课件中关键公式以图片形式嵌入，可能影响引用覆盖度。
- **进程重启中断**：服务重启后正在运行的任务会标记为 `FAILED`（`TASK_INTERRUPTED`），保留已完成章节，可通过「继续生成」手动续跑。
