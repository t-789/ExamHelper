# 存量 API 契约快照（v1，兼容基线）

- 记录时间：2026-11-11
- 原则：字段只增不改；新增接口不得改变下列响应结构与字段语义。
- 来源：`web/ApiController.java` 与 `static/app.js` 的实际调用。

| # | 方法与路径 | 响应关键字段 |
|---|---|---|
| 1 | `GET /api/health` | `status`、`llmAvailable`、`mode`、`modelPro`、`modelFlash` |
| 2 | `GET /api/import-roots` | `roots[].path`、`roots[].name`、`roots[].children[].name/path` |
| 3 | `GET /api/courses` | `course{id,name,type,createdAt}`、`documentCount`、`chunkCount`、`baselineTokens`、`taskCount` |
| 4 | `POST /api/courses` | `id`、`name`、`type`、`createdAt` |
| 5 | `DELETE /api/courses/{id}` | `deleted` |
| 6 | `GET /api/courses/{id}/documents` | `id`、`courseId`、`relPath`、`ext`、`role`、`pages`、`rawChars`、`cleanChars`、`lowTextPages`、`skipReason`、`status`、`estTokens` |
| 7 | `GET /api/courses/{id}/import-status` | `status`、`message`、`total`、`done` |
| 8 | `POST /api/courses/{id}/import` | `started`、`path` |
| 9 | `POST /api/courses/{id}/upload` | `started`、`fileName` |
| 10 | `GET /api/courses/{id}/map` | `name`、`documents`、`chunks`、`estTokens`、`files[]` |
| 11 | `GET /api/courses/{id}/stats` | `documents`、`byStatus`、`chunks`、`baselineTokens`、`rawBaselineTokens` |
| 12 | `GET /api/courses/{id}/search?q=` | `ChunkRow[]`：`id`、`documentId`、`courseId`、`seq`、`locStart`、`locEnd`、`headingPath`、`text`、`estTokens`、`summary`、`priority` |
| 13 | `POST /api/courses/{id}/tasks` | `TaskRow`：`id`、`courseId`、`request`、`status`、`error`、`baselineTokens`、`outputPath`、`createdAt`、`finishedAt` |
| 14 | `GET /api/courses/{id}/tasks` | `task`、`tokens{promptTokens,cacheHitTokens,completionTokens,calls,total}`、`sections` |
| 15 | `GET /api/tasks/{id}` | `task`、`sections[]`、`traces[]`、`tokens`、`baselineTokens`、`rawBaselineTokens`、`plan`、`warnings`、`mode` |
| 16 | `GET /api/chunks/{id}` | `chunk`、`document` |
| 17 | `GET /api/tasks/{id}/guide` | `text/html` 自包含指南 |

## 约束

1. 上述字段不得删除或重命名；新增字段只能追加。
2. `GET /api/tasks/{id}` 的 `warnings` 保留，新增质检信息放新字段。
3. `GET /api/courses/{id}/import-status` 的 `status` 仍取 `IDLE|RUNNING|DONE|FAILED`，新增阶段字段另起名。