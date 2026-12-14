# 前端（frontend/）

知源知识库的管理界面：**Vue 3 + Vite**，包含「文档管理 / 知识问答 / 评测报告」三个页面。知识问答页在 P0–P3 后支持**多轮会话（历史加载、新会话）**、**Agent 模式（展示工具步骤）**，并会展示 Query Rewrite 改写结果与缓存命中标记。

## 目录结构

```text
frontend/
├─ index.html                 # Vite 入口 HTML
├─ package.json               # 依赖与脚本（dev / build / preview）
├─ vite.config.js             # 构建配置 + 开发代理（/api、/health → 127.0.0.1:8080）
├─ src/
│  ├─ main.js                 # 应用入口
│  ├─ App.vue                 # 应用壳：侧边导航 + 页面切换 + 全局 Toast
│  ├─ api.js                  # 接口封装（同步/SSE 问答、Agent、会话加载、文档、评测、格式化工具）
│  ├─ styles.css              # 全局样式（设计变量、组件与页面样式）
│  ├─ components/
│  │  ├─ SideNav.vue          # 左侧导航
│  │  ├─ StatusBadge.vue      # 文档状态徽标
│  │  ├─ ChunkDrawer.vue      # 切块预览抽屉（分页）
│  │  └─ ToastHost.vue        # 全局提示
│  └─ views/
│     ├─ DocumentsView.vue    # 文档管理：上传、列表、状态轮询、切块、重试
│     ├─ ChatView.vue         # 知识问答：多轮会话、SSE 流式、[n] 引用、拒答、改写/缓存标记、Agent 模式与 steps
│     └─ EvaluationView.vue   # 评测报告：指标卡、策略对比、逐题排名
└─ README.md
```

## 开发

要求 Node 18+（开发环境使用 Node 24 / pnpm；CI 与 Docker 构建使用 Node 20 + pnpm 10.30.3）。

```bash
cd frontend
pnpm install
pnpm dev        # http://localhost:5173
```

开发服务器已配置代理：`/api/**`、`/health` 转发到 `http://127.0.0.1:8080`，因此需要先启动后端。

## 构建与演示

```bash
cd frontend
pnpm build      # 产物输出到 frontend/dist
```

构建结果（P0–P3 完成后实测）：`18 modules`，产物约 **103 KB JS + 17.6 KB CSS**（gzip 约 **39.5 KB + 4.4 KB**），另有 `index.html` 约 0.5 KB；本轮未引入新的运行时依赖。

- 本地演示：后端的 `spring.web.resources.static-locations` 默认包含 `file:../frontend/dist/`（相对 `backend/` 工作目录），构建后重启后端，浏览器打开 **http://localhost:8080/** 即可单端口访问（接口同源，无需 CORS）。
- Docker 演示：镜像构建阶段已把 `frontend/dist` 打进镜像并复制到 `/app/frontend/dist`，Compose 启动后同样访问 `http://localhost:${APP_PORT:-8080}/`，无需单独构建前端。

## 页面与接口

| 页面 | 后端接口 | 说明 |
|---|---|---|
| 文档管理 | `POST /api/documents`、`GET /api/documents`、`GET /api/documents/{id}`、`GET /api/documents/{id}/chunks`、`POST /api/documents/{id}/parse` | 上传后自动轮询状态：`UPLOADED → PARSING → CHUNKED → EMBEDDED`（失败为 `FAILED`，可重试）。**页面不提供删除入口**；删除仅提供后端 `DELETE /api/documents/{id}` |
| 知识问答（多轮） | `POST /api/chat`（同步）、`POST /api/chat/stream`（SSE）、`GET /api/conversations/{id}` | 请求体 `{question, topK, conversationId?}`；`conversationId` 首次提问缺省时由后端自动建会话，并在响应的 `conversationId` 字段（`meta` / `done` / 同步响应）返回；前端保存到 `localStorage`，后续追问自动带上。SSE 事件：`meta`（`refused` / `citations` / `conversationId` / `rewrittenQuery` / `cached`）→ `token`（增量文本）→ `done`（`answer` / `refused` / `citations` / `latencyMs` / `conversationId` / `rewrittenQuery` / `cached`）；异常时为 `error`（`message`） |
| 知识问答（Agent 模式） | `POST /api/agent/chat` | 请求体 `{question, topK}`；非流式。响应含 `answer`、`refused`、`citations`、`steps[]`（`step` / `tool` / `input` / `output`）、`latencyMs`；页面展示 `[n]` 引用与工具步骤列表。需模型支持 tools（以实测为准）；`app.chat.enabled=false` 时返回 503，`app.agent.enabled=false` 时接口不存在（404） |
| 评测报告 | `GET /api/evaluation/report` | 读取 `backend/eval/report.json`（由 `EvaluationTest` 生成），展示 Recall/MRR/引用准确率/拒答/P95；当前仍是 P0–P3 之前的 25 题旧评测，未重跑 |

## 知识问答页（ChatView）行为

- **多轮会话**：首次提问后保存后端返回的 `conversationId` 到 `localStorage`；刷新页面会按该 id 调 `GET /api/conversations/{id}` 恢复历史消息（含引用、拒答、缓存/改写标记）。**「新会话」** 会清空当前会话视图与本地 `conversationId`，下一条问题由后端新建会话。
- **Query Rewrite 标记**：当 `meta.rewrittenQuery` 非空时，在问题/消息旁展示「改写后的问题」；未触发改写或回退时该字段为 `null`，不展示。
- **缓存命中标记**：`meta.cached=true` 时展示「缓存命中」标记（答案由 Redis 缓存回放，耗时通常明显低于首次调用；拒答同样可能命中缓存）。
- **Agent 模式**：顶部切换「问答 / Agent」模式；Agent 模式走 `POST /api/agent/chat`（非流式，等待完整响应），回答下方展示每步工具调用（`step` / `tool` / `input` / `output`）以及 `[n]` 引用；Agent 不写会话记录、不参与多轮上下文，因此 Agent 模式下不保存/不追加 `conversationId`。
- **引用与拒答**：`[n]` 标记可展开查看来源文档、切块与原文；`refused=true` 时展示拒答提示（`知识库中未找到相关内容。`）。
- **渲染**：答案按纯文本 + `[n]` 引用渲染，未引入 Markdown 渲染库；工具步骤的 `output` 为后端截断后的文本（`app.agent.tool-output-max-chars`，默认 300 字符）。

## 当前进度

- [x] 工程搭建：Vue 3 + Vite、开发代理、构建配置
- [x] 文档管理页：上传、状态轮询、切块预览、失败重试
- [x] 知识问答页：SSE 流式回答、`[n]` 引用可展开、拒答提示
- [x] 评测报告页：指标卡、三组策略对比、逐题排名
- [x] 多轮会话：`conversationId` 持久化、历史加载、「新会话」清空、改写问题展示
- [x] 答案缓存标记：展示 `cached`（缓存命中）与 `rewrittenQuery`
- [x] Agent 模式：问答/Agent 切换、展示工具调用 `steps` 与引用
- [x] 构建与单端口托管：`pnpm build` 通过，产物由后端 / Docker 镜像托管（18 modules，约 103 KB JS / 17.6 KB CSS）

## 已知限制

- **无删除 UI**：文档管理页没有删除按钮（删除只有后端 `DELETE /api/documents/{id}`）；如需删除可调用接口或用 curl/Postman。
- **无会话列表**：多轮会话 id 仅保存在当前浏览器的 `localStorage`，没有会话历史列表/切换界面；清除浏览器存储或更换设备后，旧的 `conversationId` 不会自动恢复（服务端消息仍在，知道 id 时可调 `GET /api/conversations/{id}` 取回，但页面不提供入口）。
- **Agent 非流式**：Agent 模式等待完整结果后一次性展示，不逐 token 输出；Agent 不写会话记录、不持久化步骤，刷新后不保留。
- **改写/缓存标记仅展示**：不提供手动「强制刷新/跳过缓存」或「关闭改写」的界面开关，行为由后端 `app.cache.*` / `app.conversation.*` 配置决定。
- **Markdown 未渲染**：答案、步骤输出均为纯文本展示；表格、代码块等 Markdown 语法不会排版。
- **评测页为旧数据**：`/api/evaluation/report` 读取的 `backend/eval/report.json` 尚未在 P0–P3 新功能后重跑；页面不展示多轮/缓存/Agent 指标。
- **限流提示**：触发限流（429）时页面按通用错误展示后端返回的「请求过于频繁，请稍后再试」，不展示 `Retry-After` 倒计时。
- **构建依赖网络**：首次 `pnpm install` 需要能访问 npm 源；受限环境可在 Docker 构建时通过 `NPM_REGISTRY` 覆盖（见根 [`README.md`](../README.md)）。
