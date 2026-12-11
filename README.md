# 知源知识库（Grounded KB）

面向文档的检索增强问答平台：文档解析、混合检索、Rerank、引用溯源与效果评测。

仓库按前后端同级拆分：

| 目录 | 内容 | 技术 |
|---|---|---|
| [`backend/`](backend/README.md) | 后端服务：上传 / 解析 / 切块 / 向量化 / 混合检索 / 问答 / 评测 | Java 21、Spring Boot 3.5、PostgreSQL + pgvector、阿里云 OSS |
| [`frontend/`](frontend/README.md) | 管理界面：文档管理、知识问答、评测报告 | Vue 3 + Vite（`pnpm dev` 开发，`pnpm build` 产物由后端托管） |

## 快速开始

### 1. 启动后端

```bash
cd backend
docker compose up -d          # 启动 PostgreSQL + pgvector
mvn spring-boot:run           # 默认 http://localhost:8080
```

需要提前配置环境变量（不要提交到 Git）：

- `ALIYUN_OSS_ACCESS_KEY_ID` / `ALIYUN_OSS_ACCESS_KEY_SECRET`：OSS RAM 子账号
- `DASHSCOPE_API_KEY`：阿里云百炼 API Key（Embedding / Rerank / LLM）

### 2. 启动前端

开发模式（带热更新，`/api` 自动代理到后端 8080）：

```bash
cd frontend
pnpm install
pnpm dev                      # http://localhost:5173
```

演示模式（构建后由后端统一托管，单端口访问）：

```bash
cd frontend
pnpm build                    # 产物输出到 frontend/dist
# 然后重启后端，浏览器打开 http://localhost:8080/
```

## 测试与评测

```bash
cd backend
mvn test                                                  # 全量测试（需 Docker，Testcontainers 自动起 pgvector）
mvn test -Dtest=EvaluationTest -Deval.enabled=true        # 真实评测，生成 eval/report.{md,json}
```

## 文档索引

- 后端说明与接口文档：[`backend/README.md`](backend/README.md)
- 前端说明：[`frontend/README.md`](frontend/README.md)
- 5 分钟演示脚本与每日验收：[`backend/docs/DEMO.md`](backend/docs/DEMO.md)
- 系统架构与关键设计：[`backend/docs/ARCHITECTURE.md`](backend/docs/ARCHITECTURE.md)
- 简历项目描述草稿：[`backend/docs/RESUME.md`](backend/docs/RESUME.md)
- 面试问题准备清单：[`backend/docs/INTERVIEW.md`](backend/docs/INTERVIEW.md)
- 需求交接文档（Day 0-1，已归档）：[`backend/docs/archive/HANDOFF-day0-1.md`](backend/docs/archive/HANDOFF-day0-1.md)

## 结构约定

```text
grounded-kb/
├─ backend/     # 后端（Maven 工程根，含 docker-compose.yml、docs、samples、eval）
├─ frontend/    # 前端（Vue 3 + Vite，构建产物 dist/ 由后端托管）
└─ README.md    # 本文件：项目总览
```

前后端可独立部署：前端 `pnpm build` 的 `dist/` 可交给任意静态服务器（需给后端配 CORS）；
开发/演示阶段为简单起见由后端直接托管 `../frontend/dist/`，接口同源，无需处理跨域。
