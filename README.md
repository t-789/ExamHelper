# ExamHelper（期末复习智能体）

面向大学课程资料的复习助手：上传老师下发的课件与试卷，一次解析建索引，再按**指定章节**生成带原文出处的复习提纲与练习，并记录实际模型消耗。

本目录是可运行的作品源码，主流程已冻结为：

```
新建课程 → 上传 ZIP → 检查资料 → 选择章节与题量 → 生成 → 阅读、核对出处、下载
```

## 已实现

| 环节 | 说明 |
|---|---|
| 资料接入 | 上传 zip（保留相对路径）或从服务器目录导入；白名单只收 pdf/ppt/pptx/doc/docx；忽略锁文件与隐藏文件，跳过项写入库并列出原因 |
| 解析与清洗 | POI 读 ppt/pptx/doc/docx，PDFBox 读 pdf；去页眉页脚、页码碎片与近似重复页，保留定位类型与页码/张号 |
| 章节地图 | 支持 `第3章`、`chap3`、`3-1 引言` 等命名：`3-1`～`3-7` 归入同一逻辑章并按节排序；无法细分的文件保持独立成章 |
| 索引 | 批次摘要（有 Key 时调用 flash，否则规则摘要）、知识地图与考试蓝图落库；生成前要求索引 `DONE` |
| 计划与范围门禁 | 生成页从 `/review-chapters` 读取与执行一致的教学章节目录（排除试卷/作业）；按章节名提交，全选也显式传范围；提交前后端 `/plan/preview` 校验深度、题量、资料缺口与冲突；所选章节无可用资料时返回 400，**不回退成全课程**；无章号讲义可按章名独立生成；LOOKUP 课程选择题量会被明确拒绝 |
| 生成 | 按章循环 Writer，跨章只携带结构化 `section_memory`；每章落库后立即重组装指南，已完成章节可提前阅读与下载 |
| 溯源 | `CitationMap` 显式绑定槽位与 chunkId；知识点统一由程序补齐 `.topic` 容器与优先级字段，在线与下载共用同一筛选结构 |
| Reviewer | 规则 R1–R6 落库 + LLM 逐章复核；仅致命项触发重写，**重写上限为任务级累计**；达到上限后只保留标记 |
| 失败与中断 | 运行中、后续章节失败或重启中断时均保留已完成章节的预览/下载；运行中打开指南会标注「仍在生成 · 可读已完成章节」；进程重启后残留生成任务标记为 `FAILED` + `TASK_INTERRUPTED` |
| 用户与认证 | 开放自由注册（可通过 `EXAMHELPER_INVITE_REQUIRED=true` 开启邀请码门槛）、PBKDF2 加盐哈希、服务端会话 Cookie、登录失败锁定、越权 404、管理员后台 |
| 额度 | 用户日额度与服务器每日总额度双闸门；索引与生成入口先校验额度，再校验模型可用性 |
| token 看板 | 记录 `prompt_tokens` / `prompt_cache_hit_tokens` / `completion_tokens` 与耗时，按 agent/章节聚合 |
| 真题题库 | 独立题目单元、章节匹配、结构化 S/P 配题与跨章复用（schema v6） |
| 部署 | Dockerfile 多阶段构建（镜像内 Maven 打包）、docker-compose、`.env.example`、`install.sh` |

## 快速开始

前置：JDK 21+、Maven 3.9+。

```bash
cd project
mvn spring-boot:run
# 浏览器打开 http://localhost:8080
```

打包运行：

```bash
mvn -DskipTests package
java -jar target/examhelper-0.1.0.jar
```

换端口：`SERVER_PORT=18080 java -jar target/examhelper-0.1.0.jar`。

容器运行（推荐按提交说明执行）：

```bash
./install.sh             # 首次交互填写 API Key（可空）和管理员初始密码
```

- 镜像采用多阶段构建，**无需本地预置 jar**；首次构建会在镜像内执行 Maven 打包。
- `SERVER_PORT` 只决定宿主机映射端口，容器内固定监听 `8080`；健康检查与映射一致。
- 脚本首次部署会要求管理员初始密码；非交互运行请提前在 `.env` 或环境变量设置。普通用户可直接注册使用；管理员可登录后台管理用户与日额度。
- 密钥输入不回显，`.env` 权限设为 `600`；Docker 构建上下文排除 `.env`、运行数据和本地材料。
- 需要预装 Docker Engine/Desktop、Compose 插件与 curl；Docker 引擎须已运行。脚本不自动安装系统软件。
- 健康检查针对本次容器：缺 Key 不影响登录/上传与健康状态。宿主机改端口示例：在 `.env` 设置 `SERVER_PORT=18080`；云端需放行对应安全组端口。
- 容器按北京时间结算日额度；数据持久化在 `project/data/`。更新代码后重新执行脚本，停止用 `docker compose down`，不要删除数据目录。
- 未配置 API Key 时，索引与生成入口返回 503（不再提供离线生成演示）。

### 使用步骤

1. **新建课程**，选择课程类型（硬核核心课 / 及格导向课 / 开卷查阅课）。
2. **上传资料**：目前浏览器入口接收 zip（先压缩资料再上传）；也可从服务器只读目录导入。
3. **检查资料**：确认讲义/真题/作业分类与不可用文件（低文本、解析失败会列出原因）。
4. **建立索引**：索引 `DONE` 后生成入口才可用。
5. **确认生成计划**：勾选章节、选择深度、填写练习总题量（0 = 不配题）；页面显示「本次计划：第三章 · 7 份可用资料 · 共 5 道练习题」。
6. **生成与阅读**：已完成章节可立即预览/下载；后续失败不丢失已完成内容。
7. **核对与复用**：在指南中搜索知识点、切换优先级、点击出处查看原文；同课程再次生成复用已有索引。

## 配置

全部可通过环境变量覆盖（见 `src/main/resources/application.yml`）：

| 变量 | 默认值 | 说明 |
|---|---|---|
| `SERVER_PORT` | `8080` | HTTP 端口（容器内固定 8080，宿主机映射用该值） |
| `EXAMHELPER_DATA_DIR` | `./data` | SQLite 与生成结果目录 |
| `EXAMHELPER_IMPORT_ROOTS` | `../资料样例` | 允许导入的服务器目录，逗号分隔 |
| `EXAMHELPER_LLM_BASE_URL` | `https://api.deepseek.com/v1` | OpenAI 兼容地址 |
| `EXAMHELPER_LLM_API_KEY` | 空 | 为空时索引/生成拒绝请求（503） |
| `EXAMHELPER_MODEL_FLASH` | `deepseek-flash` | 便宜档模型（索引、复核） |
| `EXAMHELPER_MODEL_PRO` | `deepseek-v4-pro` | 强档模型（Writer） |
| `EXAMHELPER_LLM_TIMEOUT` | `180` | 单次请求超时秒数 |
| `EXAMHELPER_LLM_MAX_RETRIES` | `3` | 传输错误/429/5xx 的重试次数；输出超限与 4xx 不重试 |
| `EXAMHELPER_LLM_MOCK` | `false` | 仅测试可设为 `true` |
| `EXAMHELPER_INDEX_BATCH` | `20` | 每批索引块数 |
| `EXAMHELPER_INDEX_CONCURRENCY` | `3` | 全进程最大并行索引执行体数；同一课程仍只算一个 |
| `EXAMHELPER_INDEX_BATCH_CONCURRENCY` | `4` | 单课程分批索引的 LLM 并发数 |
| `EXAMHELPER_INDEX_LLM` | `auto` | 有 Key 时调用 flash；生产无 Key 拒绝索引 |
| `EXAMHELPER_UPLOAD_CHUNK_SIZE` | `8MB` | 分片大小，允许 1～16 MiB |
| `EXAMHELPER_UPLOAD_SESSION_TTL_HOURS` | `24` | 未完成上传会话过期小时数 |
| `EXAMHELPER_UPLOAD_CLEANUP_INTERVAL_MINUTES` | `60` | 过期上传会话清理间隔 |
| `EXAMHELPER_PLAN_BUDGET` | `10000` | 每章材料 token 预算 |
| `EXAMHELPER_PLAN_DEPTH` | `standard` | 默认内容深度 |
| `EXAMHELPER_RETRIEVE_MAX_CHUNKS` | `24` | 每章标准深度检索块数上限（brief 减半、deep 加倍） |
| `EXAMHELPER_REVIEW_LLM` | `true` | 有 Key 时逐章 LLM 复核；`false` 只跑规则 |
| `EXAMHELPER_REVIEW_MAX_REWRITE` | `1` | **任务级累计**重写上限 |
| `EXAMHELPER_REVIEW_CONTEXT_CHARS` | `400` | 复核时每条被引材料送入的摘录长度 |
| `EXAMHELPER_REVIEW_SEVERE_RULES` | 空 | 需升级为 FATAL 的 LLM 规则，逗号分隔 |
| `EXAMHELPER_QUOTA_ENABLED` | `true` | 额度开关；关闭时只计量不拦截 |
| `EXAMHELPER_DAILY_TOKEN_LIMIT` | `200000` | 用户默认日额度 |
| `EXAMHELPER_SERVER_DAILY_TOKEN_LIMIT` | `2000000` | 服务器每日总额度 |
| `EXAMHELPER_QUOTA_MIN_REQUIRED` | `200` | 创建任务/索引前的最小剩余额度 |

索引与生成仅使用用户/服务器日额度做 token 消费门禁，不设单任务 token 预算。
Indexer、Writer、Reviewer 均不发送 `max_tokens` / `max_completion_tokens`；旧的
`EXAMHELPER_INDEX_MAX_OUTPUT`、`EXAMHELPER_WRITE_MAX_OUTPUT` 及任务预算配置不再生效。
单次输出仍受模型服务默认值及容量上限约束；若服务返回 `finish_reason=length`，
系统报 `MODEL_OUTPUT_LIMIT`，保留已完成章节，不将其误报为网络不可用或原样重试。
DeepSeek [官方接口文档](https://api-docs.deepseek.com/api/create-chat-completion)（2026-11-18 核实）说明，
省略此参数时非思考模式默认 8K，思考模式默认 64K（最高 reasoning effort 为 128K）；
服务端容量不能由本项目取消，其他 OpenAI 兼容服务以其自身约定为准。
`EXAMHELPER_PLAN_BUDGET` 是检索材料的打包目标，不是计费额度，不会因累计消耗而停止任务；
按章节生成、检索选材、摘要压缩及有界重试继续生效。

任务失败或部分完成后，可在任务详情或历史任务列表点击“继续生成”：沿用同一任务与原计划，
跳过已保存章节，恢复跨章摘要，继续补齐未完成章节；全部调用用量累计，不退还失败调用费用。
当前失败章节若尚未落库，会重新生成。继续前仍检查用户/服务器日额度及课程资料可用性；
原计划缺失或原资料已变化时会提示新建任务。重复点击不会启动第二个执行体。
| `EXAMHELPER_AUTH_ENABLED` | `true` | 鉴权开关；关闭后退化为匿名访问（仅本地冒烟） |
| `EXAMHELPER_SESSION_TTL_HOURS` | `168` | 会话有效期 |
| `EXAMHELPER_LOGIN_MAX_FAILURES` | `5` | 连续登录失败次数上限 |
| `EXAMHELPER_LOGIN_LOCK_MINUTES` | `15` | 登录锁定时长 |
| `EXAMHELPER_ADMIN_USERNAME` | `admin` | 管理员用户名 |
| `EXAMHELPER_ADMIN_PASSWORD` | 空 | 管理员初始密码；为空则不创建 |
| `EXAMHELPER_PBKDF2_ITERATIONS` | `120000` | 密码哈希迭代次数（最低 10 万） |
| `EXAMHELPER_COOKIE_SECURE` | `false` | HTTPS 部署时设为 `true` |
| `EXAMHELPER_CSRF_ENABLED` | `true` | 写接口要求 `X-Requested-With: XMLHttpRequest` |
| `EXAMHELPER_INVITE_LENGTH` | `8` | 邀请码长度 |
| `EXAMHELPER_INVITE_MAX_GENERATE` | `50` | 单次批量生成上限 |
| `EXAMHELPER_INVITE_REQUIRED` | `false` | 注册是否必须携带邀请码（默认开放自由注册） |

> `.env` 不会被 Spring Boot 自动读取；`application.yml` 已配置 `spring.config.import: optional:file:.env[.properties]`，
> Docker Compose 另通过 `env_file` 注入。修改环境变量后需重启应用。

### 华为云 ECS 线上部署与本地 Docker 兜底

1. **云端 ECS 部署（x86_64）**：
   - 将 `project/` 同步至云主机，按需配置 `.env`（`EXAMHELPER_LLM_API_KEY`、`EXAMHELPER_ADMIN_PASSWORD`、`EXAMHELPER_INVITE_REQUIRED=false` 及日额度），执行 `./install.sh` 一键构建启动，并在安全组放行 `SERVER_PORT`（默认 `8080`）。
   - 若国内 ECS 直连 Maven Central / Docker Hub 较慢，可配置 Docker 镜像加速，或传入 Maven 镜像构建参数：
     ```bash
     docker compose build --build-arg MAVEN_MIRROR_URL=https://maven.aliyun.com/repository/public
     docker compose up -d
     ```
   - 也可在本地 Mac 交叉构建并导出镜像包传输至 ECS：
     ```bash
     docker buildx build --platform linux/amd64 -t examhelper:0.1.0 --load .
     docker save examhelper:0.1.0 | gzip > examhelper-amd64.tar.gz
     # 上传到 ECS 后执行：docker load < examhelper-amd64.tar.gz && docker compose up -d --no-build
     ```
2. **本地 Docker 兜底与演示数据迁移**：
   - 若需将云端已索引的预置演示课程随身携带，打包并同步云端 `project/data/`（含 `examhelper.db` 与 `output/`）到本地 `project/data/`。
   - 答辩现场若出现断网或云端不可用，在本地 `project/` 执行 `./install.sh`（或 `docker compose up -d`），1 分钟内即可在 `http://localhost:8080/` 拉起与线上一致的预置课程与已生成指南。

## API 概览

```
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

> 除健康检查与登录/注册外，所有接口都需要有效会话；写接口还需 `X-Requested-With: XMLHttpRequest`。
> 管理员接口在服务端校验角色。

## 测试

```bash
cd project
mvn test                                             # 后端：263 个用例
cd src/main/resources/static
node --test tests/node-all.test.js                   # 前端：224 个用例
```

与本次收尾直接相关的覆盖：

- `KnowledgeMapTest`：`3-1` 小节识别、同一逻辑章归并与节顺序、章标题文件优先。
- `RetrieverTest`：分节覆盖（每小节至少 1 块）、位置去重与预算上限。
- `GeneratePlanControlsTest`：控件覆盖章节/深度/题量、题量 0 关闭配题、非法输入拒绝、Writer 只收到确认计划。
- `GenerateTopicsTest`：h3 + badge → `.topic` + `data-priority`，已规范产物幂等。
- `LlmRetryTest`：`finish_reason=length` 只请求一次；429 严格按配置次数重试。
- `ReviewRewriteTest`：单章重写一次；跨章致命时重写上限为任务级累计。
- `PlanPreviewValidationTest`：空数组/非法章号/部分未知章号/小数题量在创建前返回明确错误；全选与补充说明范围冲突会提示；LOOKUP + 题量被拒绝。
- `generate-view`（前端 DOM）：全选也显式提交章节名；取消全部章节或计划冲突时不创建任务。

前端测试使用 Fake DOM，不替代真实浏览器走查。

## 历史记录管理

课程页右上角可删除课程，历史任务列表可删除已结束任务。删除需要二次确认，仅所有者可执行；运行中的生成任务、导入、索引、资料重试或合并会阻止课程删除。删除清理关联数据和指南文件，已消耗 token 不退还。质检在后台运行，用户页面不展示内部质检结果。

## 已知边界

- 不做 OCR：扫描版 PDF 标记为低文本，不提取文字；界面按「抽取文本」展示，不等于原页图像。
- 无可用模型时不提供离线生成：入口返回 503，已启动任务以 `FAILED` 结束并保留错误码。
- Reviewer 的语义复核覆盖正文与引用；结构化题目由规则校验题量、来源字段与重复，答案推导正确性仍需人工抽查。
- 图形/公式密集页面可能因抽取文本缺失影响引用支持度，演示前应人工核对。
- 生成队列为进程内单线程：多用户同时生成会排队；重启后不会自动续跑，已完成章节保留可读。
- 未完成真实浏览器端到端走查的部分（窄屏、打印、完整真题抽题流程）需在演示前人工验证；不以 Fake DOM 测试结果代替。
- 节省率对比需同任务实测；未完成对照前只展示真实用量，不展示节省率。
