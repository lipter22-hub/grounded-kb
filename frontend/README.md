# 前端（frontend/）

知源知识库的管理界面：**Vue 3 + Vite**，包含「文档管理 / 知识问答 / 评测报告」三个页面。

## 目录结构

```text
frontend/
├─ index.html                 # Vite 入口 HTML
├─ package.json               # 依赖与脚本（dev / build / preview）
├─ vite.config.js             # 构建配置 + 开发代理（/api → 127.0.0.1:8080）
├─ src/
│  ├─ main.js                 # 应用入口
│  ├─ App.vue                 # 应用壳：侧边导航 + 页面切换 + 全局 Toast
│  ├─ api.js                  # 接口封装（含 SSE 流式读取、格式化工具）
│  ├─ styles.css              # 全局样式（设计变量、组件与页面样式）
│  ├─ components/
│  │  ├─ SideNav.vue          # 左侧导航
│  │  ├─ StatusBadge.vue      # 文档状态徽标
│  │  ├─ ChunkDrawer.vue      # 切块预览抽屉（分页）
│  │  └─ ToastHost.vue        # 全局提示
│  └─ views/
│     ├─ DocumentsView.vue    # 文档管理：上传、列表、状态轮询、切块、重试
│     ├─ ChatView.vue         # 知识问答：SSE 流式回答、[n] 引用、拒答提示
│     └─ EvaluationView.vue   # 评测报告：指标卡、策略对比、逐题排名
└─ README.md
```

## 开发

要求 Node 18+（开发环境使用 Node 24 / pnpm）。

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

后端的 `spring.web.resources.static-locations` 已指向 `../frontend/dist/`，构建后重启后端，
浏览器打开 **http://localhost:8080/** 即可单端口访问（接口同源，无需 CORS）。

## 页面与接口

| 页面 | 后端接口 | 说明 |
|---|---|---|
| 文档管理 | `POST /api/documents`、`GET /api/documents`、`GET /api/documents/{id}`、`GET /api/documents/{id}/chunks`、`POST /api/documents/{id}/parse` | 上传后自动轮询状态：`UPLOADED → PARSING → CHUNKED → EMBEDDED`（失败为 `FAILED`，可重试） |
| 知识问答 | `POST /api/chat`（同步）、`POST /api/chat/stream`（SSE） | SSE 事件：`meta`（引用列表）→ `token`（增量文本）→ `done`（最终答案/引用/耗时）；找不到依据时 `refused=true` 并提示 |
| 评测报告 | `GET /api/evaluation/report` | 读取 `backend/eval/report.json`（由 `EvaluationTest` 生成），展示 Recall/MRR/引用准确率/拒答/P95 |

## 当前进度

- [x] 工程搭建：Vue 3 + Vite、开发代理、构建配置
- [x] 文档管理页：上传、状态轮询、切块预览、失败重试
- [x] 知识问答页：SSE 流式回答、`[n]` 引用可展开、拒答提示
- [x] 评测报告页：指标卡、三组策略对比、逐题排名
