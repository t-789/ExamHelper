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
| Reviewer | ✅ | 规则质检 R1–R6 落库（`review_finding`）；有 Key 时逐章 LLM 复核（只标记不改写）；仅致命项打回一次，重写后只重跑规则质检，失败不影响任务成功 |
| 用户与认证 | ✅ | 邀请码注册、PBKDF2-HMAC-SHA256 加盐哈希、服务端会话 Cookie（HttpOnly + SameSite=Lax）、登录失败锁定、停用即时生效；课程/任务/指南/片段全部做归属校验，越权返回 404 |
| 邀请码 | ✅ | 8 位 `A-Z0-9`（必含字母与数字）、全局唯一、`UNUSED/USED/DISABLED/EXPIRED` 状态机、一次性兑换、奖励日额度可累加、无效码统一文案 |
| 额度与看板 | ✅ | `agent_trace.user_id` + `user_daily_usage` 同事务累加；有效日额度 = 基础额度 + 邀请码奖励；单任务预算熔断置 `PARTIAL`；额度不足返回 429 |
| 管理后台 | ✅ | 用户列表/详情（脱敏）、重置当日用量、设置基础额度、停用/启用、批量发码/停用码、审计日志 |
| token 看板 | ✅ | 记录 `prompt_tokens` / `prompt_cache_hit_tokens` / `completion_tokens`、耗时；按 agent/章节聚合，对比双口径基线并计算节省率；新增 `userId`/`remaining` |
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
| `EXAMHELPER_INDEX_CONCURRENCY` | `3` | 全进程最大并行索引执行体数；同一课程仍只算一个执行体 |
| `EXAMHELPER_INDEX_TASK_TOKEN_BUDGET` | `120000` | 索引逻辑任务预算，按 job 跨 run 累计，`0` 关闭；与生成侧 `EXAMHELPER_TASK_TOKEN_BUDGET` 完全独立 |
| `EXAMHELPER_UPLOAD_CHUNK_SIZE` | `8MB` | 分片大小，服务端允许 1～16 MiB |
| `EXAMHELPER_UPLOAD_SESSION_TTL_HOURS` | `24` | 未完成上传会话的过期小时数 |
| `EXAMHELPER_UPLOAD_CLEANUP_INTERVAL_MINUTES` | `60` | 过期上传会话清理间隔（分钟） |
| `EXAMHELPER_PLAN_BUDGET` | `4000` | 每章材料 token 预算 |
| `EXAMHELPER_REVIEW_LLM` | `true` | 有 Key 时逐章 LLM 复核；置 `false` 只跑规则 |
| `EXAMHELPER_REVIEW_MAX_REWRITE` | `1` | 致命问题打回上限（任务级） |
| `EXAMHELPER_REVIEW_CONTEXT_CHARS` | `400` | 复核时每条被引材料送入的摘录长度 |
| `EXAMHELPER_REVIEW_SEVERE_RULES` | 空 | 需从 WARNING 升级为 FATAL 的 LLM 规则，逗号分隔 |
| `EXAMHELPER_QUOTA_ENABLED` | `true` | 额度开关；关闭时只计量不拦截 |
| `EXAMHELPER_DAILY_TOKEN_LIMIT` | `200000` | 用户未单独设置时的默认日额度 |
| `EXAMHELPER_TASK_TOKEN_BUDGET` | `120000` | 单任务预算，超限任务置 `PARTIAL` |
| `EXAMHELPER_QUOTA_MIN_REQUIRED` | `200` | 创建任务/索引前的最小剩余额度 |
| `EXAMHELPER_AUTH_ENABLED` | `true` | 鉴权开关；关闭后退化为匿名访问（仅本地冒烟） |
| `EXAMHELPER_ADMIN_USERNAME` | `admin` | 管理员用户名 |
| `EXAMHELPER_ADMIN_PASSWORD` | 空 | 管理员初始密码；为空则不创建管理员 |
| `EXAMHELPER_SESSION_TTL_HOURS` | `168` | 会话有效期 |
| `EXAMHELPER_PBKDF2_ITERATIONS` | `120000` | 密码哈希迭代次数（最低 10 万） |
| `EXAMHELPER_CSRF_ENABLED` | `true` | 写接口要求 `X-Requested-With: XMLHttpRequest` |
| `EXAMHELPER_INVITE_BONUS_TOKENS` | `50000` | 发码未指定奖励时的默认日额度 |
| `EXAMHELPER_INVITE_REQUIRED` | `true` | 注册是否必须携带邀请码 |

> `.env` 不会被 Spring Boot 自动读取。本地运行需先 `source .env` 导出变量，或依赖 `application.yml` 中的
> `spring.config.import: optional:file:.env[.properties]`；Docker Compose 通过 `env_file` 注入。
> 修改环境变量后需重启应用。索引预算 `EXAMHELPER_INDEX_TASK_TOKEN_BUDGET` 与生成预算
> `EXAMHELPER_TASK_TOKEN_BUDGET` 相互独立，不共用默认值、不合并用量。

## API 概览

```
GET    /api/health                        # 运行模式、模型与关键配置
POST   /api/auth/register                 # 邀请码注册，成功后直接下发会话
POST   /api/auth/login                    # 登录，下发 EH_SESSION Cookie
POST   /api/auth/logout                   # 登出当前会话
POST   /api/auth/logout-all               # 撤销该用户全部会话
GET    /api/auth/me                       # 当前用户公开信息
GET    /api/me/quota                      # 今日额度、已用、剩余
POST   /api/invites/redeem                # 已登录用户兑换邀请码增加日额度
GET    /api/import-roots                  # 可导入的服务器目录（仅管理员）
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
GET    /api/tasks/{id}/review             # summary{fatal,warning,rewritten,llmReviewed} + findings[]
GET    /api/tasks/{id}/guide              # 自包含 HTML 复习指南
GET    /api/chunks/{id}
GET    /api/admin/users                   # 用户列表（分页/搜索/状态过滤）
GET    /api/admin/users/{id}              # 用户详情（脱敏）
POST   /api/admin/users/{id}/quota/reset  # 重置指定日期用量计数
PUT    /api/admin/users/{id}/budget       # 设置基础日额度
PATCH  /api/admin/users/{id}/status       # 停用/启用
GET    /api/admin/invites                 # 邀请码列表
POST   /api/admin/invites                 # 批量生成邀请码（明文仅返回一次）
PATCH  /api/admin/invites/{code}          # 停用邀请码
GET    /api/admin/audit                   # 审计日志
```

> 除 `/api/health`、`/api/auth/login`、`/api/auth/register` 外，所有接口都需要有效会话；
> 写接口还需 `X-Requested-With: XMLHttpRequest`。管理员接口在服务端校验角色，前端隐藏菜单不作为安全边界。

## 测试

```bash
mvn test
```

- `ExtractionTest`：PPTX 按张、PDF 按页、DOCX 段落与表格、白名单。
- `CleanerTest`：页眉页脚、数字碎片、页码变体、目录页、近似重复页。
- `KnowledgeMapTest`：子目录归章、文件名归章、跳过/低文本过滤。
- `SchemaMigrationTest`：v1→v3 迁移、备份、回填 `loc_kind`、质检与用户体系表/列、幂等。
- `ScopeParserTest`：章节序号、章节名、前 n 章、区间、全部、出题、深度。
- `CitationMapTest` / `GuideCitationTest`：槽位映射、计划重排后出处不错位、未映射显示来源缺失。
- `MemoryCompressorTest` / `PromptBuilderTest`：记忆配额、固定前缀一致、材料不跨章混入。
- `TokenMathTest`：合计、缓存命中率、节省率与除零。
- `ReviewRuleSetTest`：R1–R6 的致命/警告分级与触发条件。
- `ReviewRewriteTest`：未映射槽位 → 致命 → LLM 复核 → 重写一次 → 复检并把已消失项标记 resolved，任务仍 `DONE`。
- `ReviewLlmTest` / `ReviewLlmDisabledTest`：复核 500 降级为 `task_event` 且任务成功；关闭复核时零 Reviewer 调用。
- `InviteCodeTest`：生成 1000 个码的格式、唯一性与去重。
- `AuthFlowTest`：401、注册登录与 Cookie 属性、邀请码一次性、失败锁定、越权 404、管理员可见 legacy、登出失效。
- `AdminFlowTest`：越权 403、用户列表脱敏、改额、停用、发码、重置与审计。
- `QuotaFlowTest`：真实 usage 与看板/额度一致、单任务预算熔断 `PARTIAL`、额度不足 429。
- `CsrfTest`：无 `X-Requested-With` 的写请求被拒。
- `EndToEndSmokeTest`：建课 → 上传 zip → 解析 → 离线生成 → 校验指南出处。

当前共 **61** 个用例通过。

## 原型边界

- 不做 OCR：扫描版 PDF 只标记「需 OCR」，不提取文字。
- 块索引的 LLM 路径有 stub 测试底座，但未接真实 Key 实测；离线路径完整可用。
- Reviewer 已完成规则 + LLM 双通道与单次打回：LLM 结论默认只标记（WARNING），需要时可配置升级为致命；复核失败只记事件，不影响任务成功。
- 用户体系已完成注册登录、邀请码、管理员与额度双闸门；未做邮箱/短信验证、找回密码、第三方登录、多租户与细粒度 RBAC。
- 登录/兑换的应用内 IP 级限流尚未实现（用户名连续失败锁定已生效）；审计日志只写与分页查询，未做导出/告警。
- 知识地图展示与索引进度已接入前端；取消/重试、时间线等运维功能待补。
- 离线模式是抽取式摘要，仅用于保证演示链路可跑，效果不等同于真实 LLM 生成。