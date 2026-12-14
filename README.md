# 知源知识库（Grounded KB）

面向文档的检索增强问答（RAG）平台：文档上传 → 解析/切块/向量化 → 混合检索（pgvector + BM25）→ RRF 融合 → Rerank → 带引用问答；在 P0–P3 增强后补齐了**多轮会话与 Query Rewrite、Redis 答案缓存、轻量 Agent 工具调用、可观测性、Redis 滑动窗口限流、本地/OSS 双存储、文档删除、Docker 多阶段镜像 + Compose 一键编排、GitHub Actions CI 与压测脚本**。

> **当前状态（P0–P3 完成态）**：后端 `mvn test` 全量 **46 个测试类 / 346 用例 / 0 失败 / 0 错误 / 3 跳过**（跳过项为需真实凭证或真实评测开关的 `EvaluationTest`、`OssFileStorageSmokeTest`×2；精确总数以 `VERIFICATION.md` 为准）；集成测试基于 Testcontainers（`pgvector/pgvector:pg17`、`redis:7-alpine`）。前端 `pnpm build` 通过（18 modules，产物约 103 KB JS / 17.6 KB CSS，gzip 约 39.5 KB / 4.4 KB）。真实模型与 Docker 端到端验收需在可联网环境按 [`backend/docs/DEMO.md`](backend/docs/DEMO.md) 的「演示脚本 v2」执行，本文档不宣称已验证容器端到端链路；Docker 构建/启动方式见下文，实际验收结论以部署环境记录为准。

## 功能亮点

| 能力 | 说明 |
|---|---|
| 文档 RAG 全链路 | 上传（PDF / Word / TXT / Markdown）→ 解析 → 切块 → 向量化 → 混合检索（pgvector 向量召回 + BM25 关键词召回）→ RRF 融合 → Rerank → `[n]` 引用溯源；无依据时拒答（`refused=true`） |
| 多轮会话 | `conversation` / `chat_message` 表（Flyway `V5__conversation.sql`）；默认保留最近 6 条消息拼历史，未摘要消息达到 8 条时把较早消息压缩进 `conversation.summary` 并只留最近 4 条原文；`GET /api/conversations/{id}` 可加载历史 |
| Query Rewrite | 会话开启、有历史且 `app.conversation.rewrite-enabled=true` 时，用 LLM 把追问改写成独立可检索问题；失败 / 空 / 与原文相同则回退原问题（`rewrittenQuery=null`） |
| Redis 答案缓存 | 键 `kb:answer:{version}:{sha256(question + "\n" + historyPrompt + "\n" + topK)}`，版本键 `kb:cache:version`；命中直接回放（不调 Embedding / Rerank / LLM，但仍写会话消息）；答案 TTL 3600s、拒答 60s；文档解析/向量化/重解析/删除成功或失败都会 bump 版本；Redis 不可用时按未命中降级，聊天不失败 |
| 轻量 Agent | `POST /api/agent/chat`：ReAct 式工具循环（`max-steps=4`），工具 `knowledge_search` / `calculator` / `current_time`；基于 DashScope OpenAI 兼容 `tools` / `tool_calls`；引用按 `chunkId` 去重并全局重编号；`knowledge_search` 带相关性门槛（与 chat 拒答阈值一致：`min-score` 0.2 / `min-vector-score` 0.2，弱相关片段不计引用）；**拒答三档**：① 有知识库引用 → 正常回答；② 无引用但 `calculator`/`current_time` 等非检索工具成功执行且模型给出有效最终文本 → 正常回答（`citations=[]`）；③ 其余（未调工具直接作答、检索无引用、工具都失败、模型只给拒答/空文本、LLM 首轮失败）→ `refused=true`，固定拒答文案 |
| 可观测性 | `X-Trace-Id`（复用合法请求头 / 否则生成 32 位 hex，写入 MDC、响应头，429 也带）；Micrometer 指标 `kb.qa.requests`、`kb.qa.latency`、`kb.qa.cache`、`kb.agent.steps`、`kb.rate_limit.rejected`；`/actuator/health|info|metrics|prometheus` 暴露；日志 pattern 带 `[%X{traceId:-}]` |
| 限流 | 按客户端 IP + 分组（`/api/chat/**` 用 `chat` 组，其余 `/api/**` 用 `default` 组）滑动窗口；`app.rate-limit.redis-enabled=true` 时用 Redis + Lua ZSET 多实例共享（键 `kb:ratelimit:{group}:{ip}`），Redis 异常自动回退内存；超限 429 + `Retry-After` + `X-Trace-Id` |
| 本地 / OSS 双存储 | `STORAGE_TYPE=local` 时原件落本地磁盘（`STORAGE_LOCAL_PATH`，key `yyyy/MM/dd/<uuid>.<ext>`，防路径穿越），`OSS_ENABLED=false` 时无需 OSS 凭据；`STORAGE_TYPE=oss` 继续走阿里云 OSS。Docker 镜像与 Compose 默认本地存储 |
| 文档删除 | `DELETE /api/documents/{id}`：删除 chunk + document + 本地/OSS 原件 + bump 缓存版本；不存在返回 404。**前端暂未提供删除按钮**（仅后端 API） |
| 部署与交付 | 多阶段 `backend/Dockerfile`（node:20-alpine 构建前端 + maven:3.9-eclipse-temurin-21 构建后端 + eclipse-temurin:21-jre-alpine 运行；非 root `app` 用户；`HEALTHCHECK` 探 `/health`；`-XX:MaxRAMPercentage=75.0`）；`backend/docker-compose.yml` 三服务（postgres + redis + app）一键启动；`.github/workflows/ci.yml`（后端测试 / 前端构建 / 镜像构建）；`scripts/loadtest.py` 纯标准库压测脚本；`backend/.env.example` 模板 |

## 技术栈

| 层 | 选型 |
|---|---|
| 后端 | Java 21、Spring Boot 3.5.16（Web / Validation / Actuator）、MyBatis-Plus 3.5.19、Flyway（V1–V5）、PDFBox 3.0.8、Apache POI 5.5.1 |
| 数据与中间件 | PostgreSQL 17 + pgvector（`pgvector/pgvector:pg17`）、Redis 7（`redis:7-alpine`，AOF；用于答案缓存与分布式限流，可选） |
| 模型服务 | 阿里云百炼 DashScope：Embedding `qwen3.7-text-embedding`（1024 维）、Rerank `qwen3.7-text-rerank`、LLM `qwen3.7-flash`（均可用环境变量覆盖；Agent 需模型支持工具调用，以实测为准） |
| 存储 | 本地磁盘（默认演示）或阿里云 OSS（`aliyun-sdk-oss` 3.18.5） |
| 可观测性 | Micrometer + Prometheus registry、Spring Boot Actuator、`X-Trace-Id` + MDC 日志 |
| 前端 | Vue 3 + Vite、pnpm（Node 20 构建 / 本地开发 Node 18+ 即可） |
| 测试 | JUnit 5 + Spring Boot Test + Testcontainers（PostgreSQL + Redis）、MockMvc、Mockito |
| 部署 / CI | Docker 多阶段构建、Docker Compose、GitHub Actions |

## 目录结构

```text
grounded-kb/
├─ backend/                       # 后端（Maven 工程根）
│  ├─ Dockerfile                  # 多阶段镜像：frontend-build → backend-build → runtime
│  ├─ docker-compose.yml          # 一键编排：postgres(pgvector) + redis + app（name: grounded-kb）
│  ├─ .env.example                # 环境变量模板（复制为 backend/.env）
│  ├─ pom.xml
│  ├─ src/main/java/com/zhiyuan/kb/
│  │  ├─ chat/                    # ChatService / ChatController：同步 + SSE 问答、改写、缓存、会话
│  │  ├─ conversation/            # 多轮会话：ConversationService / Controller / Repository
│  │  ├─ cache/                   # AnswerCache / QaCacheService / NoOpAnswerCache
│  │  ├─ agent/                   # AgentService / AgentController / tools（三个工具）
│  │  ├─ retrieval/ rerank/ embedding/   # 混合检索、RRF、Rerank、Embedding
│  │  ├─ document/                # 上传、解析、切块、向量化、文档 CRUD 与删除
│  │  ├─ storage/                 # StorageService：LocalFileStorage / OssFileStorage
│  │  ├─ common/                  # ApiResponse、异常处理、TraceIdFilter、ratelimit（Redis/内存）
│  │  ├─ metrics/                 # QaMetrics（Micrometer 指标）
│  │  ├─ evaluation/              # 离线评测（25 题）与 /api/evaluation/report
│  │  └─ config/                  # 配置属性（Chat / Cache / Conversation / Agent / RateLimit / Storage …）
│  ├─ src/main/resources/
│  │  ├─ application.yml          # 全部配置键与默认值
│  │  └─ db/migration/            # V1–V4 文档/切块/评测 + V5__conversation.sql
│  ├─ src/test/java/...           # 46 个测试类（单测 + MockMvc + Testcontainers 集成测试）
│  ├─ eval/                       # 评测题集与 report.{md,json}（当前为 25 题 3 策略旧评测）
│  ├─ samples/                    # 示例文档
│  └─ docs/                       # ARCHITECTURE / DEMO / INTERVIEW / RESUME / LEARNING 等
├─ frontend/                      # Vue 3 + Vite 管理界面（构建产物 dist/ 由后端托管）
├─ scripts/loadtest.py            # 压测 / 限流校验脚本（纯标准库）
├─ .github/workflows/ci.yml       # GitHub Actions：backend test / frontend build / docker build
├─ .dockerignore
└─ README.md                      # 本文件
```

## 一键启动（Docker Compose，推荐演示）

前置：Docker + Compose v2；一个可用的 `DASHSCOPE_API_KEY`（本地存储为默认，**无需 OSS 凭据**）。

```powershell
cd backend
Copy-Item .env.example .env          # 编辑 backend/.env，至少填入 DASHSCOPE_API_KEY=sk-...
docker compose up -d --build
# 浏览器打开 http://localhost:8080
```

Bash 等价写法：`cd backend && cp .env.example .env && docker compose up -d --build`。也可以不建 `.env`，直接在 shell 里导出 `DASHSCOPE_API_KEY`。

Compose 关键约定（与 `backend/docker-compose.yml` 一致）：

- **只读取 `backend/.env`** 做变量插值（shell 环境变量优先于 `.env`）；仓库根目录没有 `.env` 模板，直接写 `backend/.env` 即可。
- 三个服务：`postgres`（`pgvector/pgvector:pg17`，宿主机 5432，卷 `grounded_pgdata`）、`redis`（`redis:7-alpine`，AOF，宿主机 6379，卷 `grounded_redisdata`）、`app`（构建自 `backend/Dockerfile`，宿主机 `${APP_PORT:-8080}:8080`，卷 `grounded_data:/app/data` 持久化上传原件）。`app` 等待 `postgres`、`redis` 健康检查通过后启动。
- `app` 容器内默认：`REDIS_ENABLED=true`、`STORAGE_TYPE=local`、`STORAGE_LOCAL_PATH=/app/data/documents`、`OSS_ENABLED=false`；静态资源 `file:/app/frontend/dist/,classpath:/static/`（镜像内已构建前端，单端口访问）。
- 端口覆盖（8080 被占用时）：PowerShell `$env:APP_PORT=18080; docker compose up -d --build`，随后访问 `http://localhost:18080`；Bash `APP_PORT=18080 docker compose up -d --build`。
- 镜像拉取失败 / 网络受限时，用环境变量覆盖基础镜像与源（也可写进 `backend/.env`）：
  `DOCKER_NODE_IMAGE`、`DOCKER_MAVEN_IMAGE`、`DOCKER_JRE_IMAGE`、`NPM_REGISTRY`、`MAVEN_MIRROR_URL`（在 `Dockerfile` 的 `ARG` / compose 的 `build.args` / `.env.example` 中一一对应）。
- 清理：`docker compose down`（保留数据卷）；`docker compose down -v` 才会删除数据卷（慎用）。
- 不使用 compose 时，可在仓库根目录直接构建镜像：`docker build -f backend/Dockerfile -t grounded-kb-app .`（构建上下文为仓库根目录；前端与后端都在镜像内构建，镜像构建阶段跳过后端测试）。

> 说明：上述为仓库提供的构建与启动方式；Docker 镜像构建、Compose 启动、容器健康检查与真机问答的端到端验收由部署环境按 [`backend/docs/DEMO.md`](backend/docs/DEMO.md) 的「演示脚本 v2（P0–P3）」执行。本机 Docker Hub 直连超时属常见网络问题，按上文覆盖镜像变量即可。

## 本地开发启动

### 1. 启动依赖（PostgreSQL + Redis）

```powershell
cd backend
docker compose up -d postgres redis     # 只起依赖；不启用 Redis 缓存/限流时也可只起 postgres
```

数据库默认：`jdbc:postgresql://localhost:5432/grounded_kb`，用户/密码 `grounded` / `grounded`（可用 `DB_URL` / `DB_USER` / `DB_PASSWORD` 覆盖）。

### 2. 启动后端

```powershell
cd backend
$env:DASHSCOPE_API_KEY = "sk-..."     # 必填：Embedding / Rerank / LLM
# 本地存储（无需 OSS 凭据；application.yml 默认是 OSS，需显式切到 local）：
$env:STORAGE_TYPE = "local"; $env:OSS_ENABLED = "false"
# 可选：启用 Redis 答案缓存 + Redis 限流（需先启动 redis）
$env:REDIS_ENABLED = "true"
mvn spring-boot:run                   # 默认 http://localhost:8080
```

- 不设 `STORAGE_TYPE` 时默认走 OSS（`STORAGE_TYPE=oss`、`OSS_ENABLED=true`），需要 `ALIYUN_OSS_ACCESS_KEY_ID` / `ALIYUN_OSS_ACCESS_KEY_SECRET`；Docker 镜像与 Compose 已默认本地存储。
- 默认 `REDIS_ENABLED=false`：缓存使用 `NoOpAnswerCache`（不缓存），限流使用内存滑动窗口；打开后缓存使用 Redis，限流自动切到 Redis 滑窗（`app.rate-limit.redis-enabled` 默认继承 `app.redis.enabled`）。
- 本地开发时 `spring.web.resources.static-locations` 默认包含 `file:../frontend/dist/`（相对 `backend/` 工作目录）；`pnpm build` 后重启后端即可在 8080 单端口访问。
- 端口覆盖：`$env:SERVER_PORT = "18080"`（后端）、`APP_PORT`（compose）。

### 3. 启动前端（开发模式）

```powershell
cd frontend
pnpm install
pnpm dev                              # http://localhost:5173，/api 与 /health 代理到 127.0.0.1:8080
```

演示模式（单端口）：`cd frontend; pnpm build` 生成 `frontend/dist`，重启后端后访问 `http://localhost:8080/`（接口同源，无需 CORS）。

## 测试与评测

```powershell
cd backend
mvn test                                                        # 全量：46 个测试类 / 346 用例；需 Docker（Testcontainers 自动起 pgvector + redis）
mvn test -Dtest=EvaluationTest -Deval.enabled=true              # 真实评测（25 题，需 DASHSCOPE_API_KEY），重写 eval/report.{md,json}
mvn test -Dtest=OssFileStorageSmokeTest -Doss.smoke=true        # OSS 冒烟（需真实 OSS 凭据），默认跳过
```

- 默认跳过项（3 个用例）：`EvaluationTest`（需 `-Deval.enabled=true`）、`OssFileStorageSmokeTest`（需 `-Doss.smoke=true` 与真实 OSS 凭据）。
- 集成测试用 `@Testcontainers` 拉起 `pgvector/pgvector:pg17` 与 `redis:7-alpine`；本机无 Docker 时相关集成测试会被跳过或失败（`disabledWithoutDocker=true` 的类会跳过）。`RedisEnabledStackIntegrationTest` 覆盖 Redis 缓存命中、Redis 限流 429、删除 bump 缓存版本与本地文件删除、上传写入本地目录。
- **评测现状**：`backend/eval/report.{md,json}` 仍是 P0–P3 之前的 25 题 3 策略离线检索评测结果（Recall@5 1.0、MRR@10 A 0.925 / B 0.910 / C 0.975、引用准确率 88.9%、拒答 25/25、P95 约 12.8s）；**新功能合入后尚未重跑评测**。尚不支持 LLM-as-judge / RAGAS 生成质量评测。

前端构建：

```powershell
cd frontend
pnpm build                                                      # 产物 frontend/dist；约 103 KB JS + 17.6 KB CSS（gzip 约 39.5 / 4.4 KB）
```

## 压测

`scripts/loadtest.py` 为纯标准库脚本（无需安装第三方包），默认针对已启动的服务 `http://127.0.0.1:8080`，使用 `backend/eval/questions.jsonl` 中 `should_refuse=false` 的题目轮转（缺失时回退内置题）。

```powershell
python scripts/loadtest.py --help                               # 查看全部参数
python scripts/loadtest.py --mode chat --concurrency 5 --total 20 --spoof-ip
python scripts/loadtest.py --mode search --concurrency 10 --total 100 --spoof-ip
python scripts/loadtest.py --rate-limit-test --chat-limit 20     # 校验 429 + Retry-After（需与服务端 RATE_LIMIT_CHAT_LIMIT 一致）
```

常用参数：`--base-url`（默认 `http://127.0.0.1:8080`）、`--mode chat|search`、`--concurrency`、`--total`、`--top-k`、`--candidates`（search）、`--timeout`、`--questions-file`、`--output`（默认 `scripts/loadtest-report.json`，同时输出同名 `.md` 摘要）。

注意事项：

- 压测会真实调用模型（chat 模式）与检索接口，需要有效 `DASHSCOPE_API_KEY`，费用与耗时以实际环境为准；报告中的 QPS / P95 是压测观察值，取决于机器、并发与模型响应，不代表固定承诺。
- `--spoof-ip` 让每个请求带随机 `X-Forwarded-For` 以规避限流（`RateLimitFilter` 信任该头首个 IP）。**仅用于压测/演示**；生产环境必须部署在可信反向代理之后并正确配置转发头，否则可被伪造绕过限流。
- `--rate-limit-test` 用同一 IP 连续发 `chat-limit + 5` 次 `/api/chat` 请求，验证前 `chat-limit` 次放行、后续返回 429 且带 `Retry-After`；服务端 `RATE_LIMIT_CHAT_LIMIT` 需与 `--chat-limit` 一致（默认 20）。
- 退出码：压测模式正常结束返回 0；`--rate-limit-test` 通过 0 / 失败 1；参数错误 2。
- 压测前建议确认限流阈值：默认 `chat-limit=20 次/分钟`、`default-limit=120 次/分钟`（`RATE_LIMIT_*` / `app.rate-limit.*` 可调）。

## CI（GitHub Actions）

`.github/workflows/ci.yml` 在 `push` / `pull_request` 到 `main` 时触发，三个 job：

| Job | 内容 |
|---|---|
| `backend` | Ubuntu + Temurin 21 + Maven 缓存；`mvn -B -ntp -f backend/pom.xml test`（ubuntu-latest 自带 Docker，Testcontainers 可运行）；失败时上传 surefire 报告 |
| `frontend` | Node 20 + pnpm 10.30.3；`pnpm install --frozen-lockfile`、`pnpm build` |
| `docker` | 依赖前两个 job；`docker build --file backend/Dockerfile --tag grounded-kb-app:ci .`（验证镜像可构建） |

`EvaluationTest` 与 `OssFileStorageSmokeTest` 不在 CI 中默认执行（需真实模型/OSS 凭证，分别用 `-Deval.enabled=true`、`-Doss.smoke=true` 触发）。

## 文档索引

- 后端说明、接口与全部配置项：[`backend/README.md`](backend/README.md)
- 前端页面与接口：[`frontend/README.md`](frontend/README.md)
- 系统架构与关键设计（含 P0–P3 设计章节）：[`backend/docs/ARCHITECTURE.md`](backend/docs/ARCHITECTURE.md)
- 演示脚本与每日验收（含「演示脚本 v2（P0–P3）」）：[`backend/docs/DEMO.md`](backend/docs/DEMO.md)
- 简历项目描述草稿：[`backend/docs/RESUME.md`](backend/docs/RESUME.md)
- 面试问题准备清单：[`backend/docs/INTERVIEW.md`](backend/docs/INTERVIEW.md)
- 学习笔记：[`backend/docs/LEARNING.md`](backend/docs/LEARNING.md)
- 需求交接文档（Day 0-1，已归档）：[`backend/docs/archive/HANDOFF-day0-1.md`](backend/docs/archive/HANDOFF-day0-1.md)

## 已知限制

- **评测**：只有 25 题离线检索评测（Recall@K / MRR / 引用准确率 / 拒答 / P95），**未实现** LLM-as-judge / RAGAS 生成质量评测；`eval/report.*` 尚未在 P0–P3 新功能后重跑（多轮、缓存、Agent 未纳入评测）。
- **缓存**：`app.cache.lock-ttl-ms` / `lock-wait-ms` 为预留配置，**未实现**分布式防击穿锁（并发未命中可能重复调用模型）；版本 bump 使旧缓存键整体失效但不会主动清理（依赖 TTL 自然过期）；缓存命中仅校验键与版本，不校验语料实时性。
- **Agent**：不写会话记录（不落 `chat_message`）、不做流式输出、不持久化步骤；`/api/agent/chat` 不在 `/api/chat` 前缀内，按 `default` 限流组计数；拒答按三档规则（有引用 / 非检索工具成功 / 其余拒答），无引用不代表一定拒答（计算、时间类问题可以正常回答且 `citations=[]`）；依赖模型 function calling 能力——需使用支持 `tools` / `tool_calls` 的模型（如 `qwen3.7-flash`，以实测为准），若模型不支持 tools 返回 400，`AgentService` 捕获后结束工具循环并按三档规则拒答（日志 warn，`steps` 可能为空，不透传 400），需在 `app.chat.model`（`CHAT_MODEL`）切换模型。`app.chat.enabled=false` 时 Agent 返回 503，`app.agent.enabled=false` 时不注册 Agent 接口（404）。
- **删除**：仅提供后端 `DELETE /api/documents/{id}`，**前端没有删除按钮**；删除与正在进行中的异步解析并发时，异步任务的后续切块写入/状态更新可能失败或影响 0 行，失败信息只记日志，不会把已删除文档写回（以 `DocumentService.deleteDocument` 代码注释为准）。
- **限流**：内存限流仅单机生效；Redis 滑窗用于多实例共享，但 Redis 异常时会回退内存（各实例计数短暂不一致）；`X-Forwarded-For` 被直接信任（取首个 IP），生产必须置于可信代理之后。
- **Docker / 网络**：Dockerfile 与 Compose 的构建、启动方式已就绪，但本机 Docker Hub 直连可能超时，可用 `DOCKER_NODE_IMAGE` / `DOCKER_MAVEN_IMAGE` / `DOCKER_JRE_IMAGE` / `NPM_REGISTRY` / `MAVEN_MIRROR_URL` 覆盖；**容器端到端验收以部署环境实测为准**（见 `backend/docs/DEMO.md` 演示脚本 v2）。
- **端口**：8080 被占用时，Compose 用 `APP_PORT` 覆盖，本地 `mvn spring-boot:run` 用 `SERVER_PORT` 覆盖；压测脚本用 `--base-url` 指定实际地址。
- **OSS**：仍完整支持（`STORAGE_TYPE=oss` + `OSS_ENABLED=true` + `ALIYUN_OSS_ACCESS_KEY_ID/SECRET`），但默认演示链路已切换为本地存储，OSS 冒烟测试（`OssFileStorageSmokeTest`）需真实凭据且默认跳过。

## 结构约定

```text
grounded-kb/
├─ backend/     # 后端（Maven 工程根，含 Dockerfile、docker-compose.yml、docs、samples、eval）
├─ frontend/    # 前端（Vue 3 + Vite，构建产物 dist/ 由后端托管，镜像内也会构建）
├─ scripts/     # 压测脚本等
├─ .github/     # CI 工作流
└─ README.md    # 本文件：项目总览
```

前后端可独立部署：前端 `pnpm build` 的 `dist/` 可交给任意静态服务器（需给后端配 CORS）；开发/演示阶段由后端直接托管 `frontend/dist/`（本地相对 `../frontend/dist/`，镜像内 `/app/frontend/dist/`），接口同源，无需处理跨域。
