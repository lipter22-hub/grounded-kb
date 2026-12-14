# 验证记录（VERIFICATION）

> 记录时间：2026-12-14 21:30（Asia/Shanghai）。记录人：lead（AI 协作）。
> 原则：本文件只记录**实际执行过**的验证与观察值；未执行的项目明确写「未验证」。环境为本机 Windows 11 + Docker Desktop——本机 Docker Hub 直连受限（构建用镜像覆盖变量）、8080 被无关进程占用（验证用 `APP_PORT=18080`）。CI 仅在本地做了 YAML/actionlint 级检查，未在 GitHub Actions runner 实跑。

## 1. 验证环境

| 项 | 值 |
| --- | --- |
| 后端 | Spring Boot 3.5.16 / Java 21 / Maven 3.9.11 |
| 存储 | PostgreSQL 17 + pgvector（`pgvector/pgvector:pg17`，5432）+ Redis 7（`redis:7-alpine`，6379） |
| 构建 | Docker Desktop；本机使用覆盖变量 `DOCKER_MAVEN_IMAGE=dockerproxy.net/library/maven:3.9-eclipse-temurin-21`、`NPM_REGISTRY=https://registry.npmmirror.com`、`MAVEN_MIRROR_URL=https://maven.aliyun.com/repository/public` |
| 镜像 | `grounded-kb-app:latest`，约 450MB（多阶段：node:20-alpine 前端 → maven 3.9 构建 → eclipse-temurin:21-jre-alpine 运行，非 root 用户 `app`） |
| 端口 | 本机 8080 被无关 Java 进程占用 → 验证使用 `APP_PORT=18080`；正式部署用默认 8080 |
| 测试依赖 | Testcontainers 自动起 `pgvector/pgvector:pg17` + `redis:7-alpine`；`@Testcontainers(disabledWithoutDocker=true)` 在无 Docker 时跳过 |

## 2. 自动化测试

命令：`cd backend && mvn -q test`

最后修改（`KnowledgeSearchTool` 相关性门槛）后结果（2026-12-14 21:26）：

| 指标 | 值 |
| --- | --- |
| 测试类 | 46 |
| 用例 | **346** |
| 失败 / 错误 | 0 / 0 |
| 跳过 | 3（`EvaluationTest`×1 需 `-Deval.enabled=true`；`OssFileStorageSmokeTest`×2 需 `-Doss.smoke=true` 与真实 OSS 凭据） |
| 退出码 | 0 |

定向回归（lead 执行）：`mvn -q test -Dtest="KnowledgeSearchToolTest,AgentServiceTest,AgentControllerTest"` → exit 0；`KnowledgeSearchToolTest` 12 用例（原 9 + 知识库外弱相关 3）。

覆盖范围（P0–P3 新增）：多轮会话（`ConversationServiceTest`/`ConversationControllerTest`/`ConversationControllerDisabledTest`）、答案缓存（`QaCacheServiceTest`/`CacheConfigTest`/`RedisInfraIntegrationTest`）、Agent（`AgentServiceTest` 27、`AgentControllerTest`、`AgentControllerDisabledTest`、`KnowledgeSearchToolTest` 12、`CalculatorToolTest`、`CurrentTimeToolTest`）、Redis 限流（`RedisSlidingWindowRateLimiterTest`/`RateLimitConfigTest`/`RateLimitFilterTest`/`RateLimitIntegrationTest`）、可观测性（`TraceIdFilterTest`）、本地存储与删除（`LocalFileStorageTest`/`StorageConfigTest`/`DocumentServiceTest`/`DocumentControllerTest`）、整栈（`RedisEnabledStackIntegrationTest`：真实 Redis + PostgreSQL，覆盖缓存命中、Redis 限流 429 + traceId、删除 bump 与本地文件删除、上传写本地目录）。

## 3. 构建与启动

本机构建（含镜像覆盖变量）：

```powershell
$env:APP_PORT = "18080"
$env:DASHSCOPE_API_KEY = [Environment]::GetEnvironmentVariable('DASHSCOPE_API_KEY','User')
$env:DOCKER_MAVEN_IMAGE = 'dockerproxy.net/library/maven:3.9-eclipse-temurin-21'
$env:NPM_REGISTRY = 'https://registry.npmmirror.com'
$env:MAVEN_MIRROR_URL = 'https://maven.aliyun.com/repository/public'
cd backend
docker compose build app      # 增量：仅 backend jar 层重建，约 21s
docker compose up -d          # 三容器：app(18080->8080) + postgres(5432) + redis(6379)，均 healthy
```

干净环境一键启动（目标形态）：

```powershell
copy backend\.env.example backend\.env   # 填 DASHSCOPE_API_KEY（compose 只读 backend/.env 做插值；根 .env 不参与）
cd backend
docker compose up -d --build             # http://localhost:8080
docker compose down                      # 停（保留卷；down -v 才删数据）
```

启动后 compose 生效配置：`REDIS_ENABLED=true`、`STORAGE_TYPE=local`、`OSS_ENABLED=false`、`RATE_LIMIT_REDIS_ENABLED` 跟随 `REDIS_ENABLED`。

## 4. 端到端验证（默认 compose，18080）

基于 `verify.py pre`（**21/21 PASS**）与 `verify.py post`（**10/10 PASS**）+ 定向用例（run3，21:30，镜像 `589efe55ed4d`；run2 用镜像 `9d0394f9150d` 同样 21/21 + 10/10 通过，关键数值为 id=11、conv=64、版本 2→3、3→4）：

| 项 | 验证结果 |
| --- | --- |
| 健康检查 | `/health` 200 `{"status":"UP","service":"grounded-kb"}`；`/actuator/health` UP；`/` 200（title 知源知识库 · Grounded KB）、静态 JS/CSS 200；`/actuator/prometheus` 200（约 34KB）；`/actuator/metrics` 200 |
| TraceId | 传入 `X-Trace-Id` 原样回显；未传时生成 32 位 hex；响应头带 `X-Trace-Id`；日志 pattern 含 `[traceId]` |
| 上传→解析（local） | 上传 `nebula-plan.md` → id=12，落盘 `/app/data/documents/2026/12/14/48dec5b0-6f62-499f-8204-9bb01d07a2b2.md`；`POST /api/documents/12/parse` 异步解析到 EMBEDDED；`kb:cache:version` 4→5 |
| 检索 | `POST /api/search` 命中 nebula×2（向量 + BM25 + RRF + Rerank） |
| 同步问答 | `POST /api/chat`：引用 5 条、`refused=false`、answer 含 `[n]`；天气等知识库外问题 `refused=true`、固定拒答文案 |
| SSE | `POST /api/chat/stream`：非缓存 32 events / 30 tokens，token 拼接 == `done.answer`；缓存命中 3 events（meta.cached=true / 单 token / done.cached=true） |
| 多轮 + 改写 | conv=77 追问 → `rewrittenQuery="星云计划 NEBULA-2026 上线当天的具体开始时间是几点？"`，会话消息 4 条；`GET /api/conversations/77` 200 |
| 答案缓存 | 同问题第二次 10.23s → **0.02s**（cached=true，answer 一致）；同会话重复提问按设计 cached=false（键含 historyPrompt）；拒答也缓存 |
| 限流 | 临时 `RATE_LIMIT_CHAT_LIMIT=2`：前 2 次 200，随后 429 + `Retry-After`，带 traceId 与 `kb.rate_limit.rejected`；`--rate-limit-test --chat-limit 20`：25 次 = 20×200 + 5×429 PASS |
| 删除 | `DELETE /api/documents/12` → 200 `{code:200,message:success,data:null}`；`GET /api/documents/12` → 404 `文档不存在: 12`；列表 9 条不含 12；本地文件移除；`kb:cache:version` 5→6；删除后再问 cached=false 且不再引用 nebula；`POST /api/documents/2/parse`（EMBEDDED）→ 409 |
| 评测报告 | `GET /api/evaluation/report` 200（classpath `eval/report.json` 兜底） |
| 指标 | `kb.qa.requests{mode,refused,cached}`、`kb.qa.latency`、`kb.qa.cache{result}`、`kb.agent.steps`、`kb.rate_limit.rejected{group}`；`kb:answer:*` 25 键（v1:5、v2:14、v3:5、v5:5、v6:1）；`kb:cache:version`=6；`kb:ratelimit:{default,chat}:172.23.0.1` |
| 持久化 | `docker compose restart app` → 11 次轮询内 healthy、restarts=0；doc 12 仍 EMBEDDED、本地文件仍在（1 个）、列表 10 条；会话/缓存/版本号保留 |
| 文档摘要 | `/api/documents/summary`：total=9、EMBEDDED=6、FAILED=3（3 篇为历史遗留失败文档） |
| 前端 | `pnpm build` 通过（18 modules，103.2 KB JS / 17.6 KB CSS，gzip 39.5/4.4 KB）；页面可打开、静态产物由后端托管 |

## 5. Agent 模式修复与复测

### 5.1 三档拒答（`AgentService`，已修复并验证）

- 缺陷（infra 首轮复测发现）：`/api/agent/chat` 对 `12*34 等于多少？` 正确调用 calculator 并生成 `12 * 34 = 408。`，但因 citations 为空被判 `refused=true` 且输出固定拒答文案。
- 修复（lead）：三档判定——① 收集到 `knowledge_search` 非空 citations → `refused=false`（模型文本 / 引用兜底 / 补引用标记）；② 无 citations 但 `calculator`/`current_time` 等非检索工具成功执行且模型给出有效最终文本 → `refused=false`、`citations=[]`；③ 其余（未调工具直接作答、检索无引用、工具失败、仅拒答/空文本、LLM 首轮失败）→ `refused=true` 固定文案。新增 `nonKnowledgeToolSucceeded`、`hasUsableFinalText`；`AgentServiceTest` 27 用例。
- 修复后定向复测（infra，`agent_fix_checks.py` **6/6 PASS**）：

| 用例 | refused | steps/tools | citations | answer |
| --- | --- | --- | --- | --- |
| `12*34 等于多少？` | false | [calculator] | 0 | `12 * 34 = 408。` |
| `现在几点了？` | false | [current_time] | 0 | `现在是 2026年12月14日 21:21:32（北京时间）。` |
| `知源知识库支持哪些文档格式？` | false | [knowledge_search] | 5 | 四种格式完整回答 |
| `你好` | true | [] | 0 | 固定拒答文案 |
| `帮我写一首关于春天的诗` | true | [] | 0 | 固定拒答文案 |
| 指标 F | — | — | — | `kb.agent.steps` COUNT=10 TOTAL=7；`kb.qa.requests`=10（mode=agent）；`kb.qa.latency` count=10 |

- 证据：`C:\Users\22563\AppData\Local\Temp\gkb-retest\agent-fix-checks.json` 等。

### 5.2 知识库外问题的相关性门槛（`KnowledgeSearchTool`，已修复并复测）

- 缺陷（infra 发现的边界行为）：`/api/chat` 对「今天北京天气怎么样？」`refused=true` 固定文案；`/api/agent/chat` 因 `knowledge_search` 无相关性门槛，总能返回 top-5 弱相关片段 → citations 非空 → 模型拒答后用引用摘要兜底 → `refused=false`。
- 修复（lead，`KnowledgeSearchTool.hasRelevantEvidence`）：复用与 `ChatService.shouldRefuse` 相同的阈值——Rerank 生效时 `top.getScore() < app.chat.min-score`（0.2）视为无相关资料；Rerank 降级时 `vectorScore == null || < app.chat.min-vector-score`（0.2）也视为无资料。无资料时不输出 citations/summary，输出 `{"query":..,"total":0,"citations":[],"summary":"","note":"未检索到与查询相关的知识库内容，请如实告知用户知识库中未找到相关内容，不要编造。"}` → Agent 落档③ `refused=true` 固定文案。`KnowledgeSearchToolTest` 新增 3 用例（低 rerank 分；降级低/缺失向量分；降级高向量分保留引用）。
- 修复后定向复测（infra，`agent-gate-checks.py` **9/9 PASS**，镜像 `589efe55ed4d`，21:28）：

| 用例 | HTTP/耗时 | refused | steps/tools | citations | answer |
| --- | --- | --- | --- | --- | --- |
| Agent：今天北京天气怎么样？ | 200 / 9.28s | **true** | `knowledge_search`×1 | **0** | 固定拒答文案 |
| Agent：量子纠缠是什么？ | 200 / 2.85s | **true**（本次） | `knowledge_search`×1 | **0** | 固定拒答文案（见 §5.3 边缘） |
| Agent：知源知识库支持哪些文档格式？ | 200 / 4.01s | false | `knowledge_search`×1 | 5（product-guide.md、DEMO.md×4） | 四种格式完整回答 |
| Agent：12*34 等于多少？ | 200 / 2.22s | false | `calculator`×1 | 0 | `12*34 等于 408。` |
| Agent：现在几点了？ | 200 / 2.96s | false | `current_time`×1 | 0 | `现在是 2026年12月14日 21:27:53（Asia/Shanghai 时区）。` |
| Agent：你好 / 帮我写一首关于春天的诗 | 200 / 1.78s、6.56s | **true** | `[]`（0 步） | 0 | 固定拒答文案 |
| `/api/chat`：今天北京天气怎么样？ / 量子纠缠是什么？ | 200 / 0.47s、0.55s | **true** | — | 5（弱引用，阈值拒答后仍返回） | 固定拒答文案（cached=false） |

- 门槛原始证据（`agent-gate-raw.json`）：天气的 `knowledge_search` 步骤输出为 `{"query":"北京天气","total":0,"citations":[],"summary":""}`（`total=0`）→ Agent 落档③ → `refused=true`、`citations=[]`；日志 `Agent 问答完成 question=今天北京天气怎么样？ refused=true citations=0 steps=1`。
- 指标（本次重建后累计）：`kb.agent.steps COUNT=7 TOTAL=5`；`kb.qa.requests COUNT=9`（7 agent + 2 chat，refused=[false|true]、cached=false）；`kb.qa.latency` count=9 total=30.069s max=8.898s；重启后归零（`kb.agent.steps` 404 懒注册、`kb.qa.requests=2`）。
- 证据目录：`C:\Users\22563\AppData\Local\Temp\gkb-retest\`（`agent-gate-checks.json`、`agent-gate-raw.json`、`agent-gate-logs.txt`、`verify-result-{pre,post}-run3.json` 等；机器本地，不入库）。

### 5.3 已知边缘：阈值附近的非确定性（如实记录）

- 同一问题「量子纠缠是什么？」连续 5 次 Agent：rerank topScore 抖动——**0.1812**（<0.2 → `refused=true`、citations=0、固定文案，3 次）/ **0.2668**（≥0.2 → `refused=false`、citations=5 弱引用、引用摘要兜底，2 次）→ Agent 侧约 2/5 概率仍不拒答。
- 天气稳定：`今天北京天气怎么样？` topScore=0.118 / 0.175（均 <0.2）→ 3 次全部 `refused=true`、citations=0。
- 原因：门槛本身按设计工作（<0.2 → `total=0` 无引用 → 档③拒答；≥0.2 → 5 条弱引用 → 档①不拒答），但 DashScope rerank 对同一问题的 topScore 在 0.18/0.27 两档间抖动，跨过 `app.chat.min-score=0.2`；Chat 侧 4 个量子变体 topScore 0.178–0.1997 均 <0.2 → `/api/chat` 均 `refused=true`（且 `ChatService` 另有 `isRefusalText` 对模型拒答文本归一，Agent 无此归一，边缘时 chat 更稳）。
- 结论与决策：属**外部 rerank 服务分数抖动 + 固定阈值边缘效应**（Agent 与 chat 共用同一 `app.chat.min-score=0.2`，没有放水）；已如实记录为已知限制，**未**上调默认阈值（避免影响 chat 行为、旧评测口径与既有单测），**未**在 AgentService 档①增加模型拒答归一（会改变档①语义与文档/测试）。后续可选：上调 `app.chat.min-score`（需重跑评测/单测）或 AgentService 档①加入 `isRefusalText` 归一（需同步更新档①文档与测试）。
- 证据：`agent-gate-variance.json`、`chat-gate-variance.json`、`agent-gate-logs.txt`。

## 6. 压测（`scripts/loadtest.py`，纯标准库）

- **search**：`--mode search --concurrency 5 --total 50` → 50/50、0 错误、22.82 req/s，P50 249.7 / P95 1082.7 / P99 1098.5 ms。
- **chat**：`--mode chat --concurrency 2 --total 20` → 20/20、0 错误、0.43 req/s，P50 10686.6 / P95 16307.5 / P99 17855.9 ms，refused 7/20（数据覆盖差异：3 篇历史 FAILED 文档）——延迟主要来自外部 LLM 同步补全（7–15s）。
- **限流**：`--rate-limit-test --chat-limit 20` → 25 次 = 20×200 + 5×429、`Retry-After=60`、PASS（exit 0）。
- 说明：以上为本机 + 真实外部 DashScope 的观察值，不代表生产容量；用于证明压测脚本可用与链路稳定性。

## 7. 评测（Day6 旧口径，P0–P3 合入后未重跑）

- 25 题（20 可回答 + 5 应拒答）/ 6 篇文档（含 3 篇干扰）。
- 策略：A 纯向量、B 混合 RRF、C 混合 + Rerank。
- 结果：Recall@5/@10 全 1.0；MRR@10 A 0.925 / B 0.910 / C 0.975；C 引用准确率 24/27（88.9%）、拒答 25/25、P95 12800ms。
- 未做 RAGAS / LLM-as-judge；P0–P3 合入后**未重跑**评测。

## 8. 已知限制（与代码/部署一致）

- 缓存键含 `historyPrompt`：同问题 + 同历史才命中；同会话重复提问按设计 miss。
- 防击穿锁（`app.cache.lock-*`）仅预留未实现；Redis 宕机降级由单测覆盖（`QaCacheService` 降级 miss / put 忽略；Redis 限流回退内存），未做真实宕机演练。
- `kb.agent.steps` / `kb.rate_limit.rejected` 为懒注册；所有指标进程内累计，重启清零。
- 旧版本缓存键等 TTL 过期，不主动清理；`kb:cache:version` bump 后旧键自然淘汰。
- Agent 不落库、不流式、步骤不持久化；`/api/agent/chat` 走 `default` 限流组；知识库外问题经相关性门槛返回空引用后拒答（§5.2）；真实 function calling 已验证可用（`qwen3.7-flash`，见 §5.1）。
- 文档删除无前端 UI（仅 API）；Agent 不做历史恢复。
- 阈值边缘非确定：知识库外弱相关问题（如「量子纠缠是什么？」）rerank topScore 在 0.18–0.27 间抖动，Agent 侧约 2/5 概率返回 `refused=false` + 5 条弱引用（§5.3）；Chat 侧因另有模型拒答文本归一表现更稳。
- OSS 模式（`application.yml` 默认）与 local 模式（compose 设定）切换需显式改 `STORAGE_TYPE`；旧 OSS 文件不迁移。
- CI 仅本地 YAML/actionlint 校验，未在 GitHub runner 实跑；镜像构建依赖 Docker Hub / 镜像源可达性。
- 本机 8080 被无关进程占用（验证用 18080）；Docker Hub 直连受限（构建用覆盖变量）。
- 3 篇历史 FAILED 文档保留在库中（演示数据）。
- 评测仍为旧结果、未重跑；未做 RAGAS。

## 9. 清理与安全

- 仓库不含 `.env`（`.gitignore` 忽略 `.env` / `.env.*`，保留 `.env.example`）；`git grep` 密钥扫描仅命中 `.env.example` 占位符 `sk-xxxx…`。
- `scripts/` 仅 `loadtest.py`（无 `__pycache__`）；`backend/target` 已忽略。
- Docker 镜像以非 root 用户 `app` 运行；`.dockerignore` 排除 `.git`、`target`、`.env`、`node_modules` 等。
- 本机验证证据保留在 `C:\Users\22563\AppData\Local\Temp\gkb-retest\`（脚本、JSON、日志、压测报告）；临时容器保留在 18080 便于复查。
- 临时脚本/预览图在提交前已清理（`backend/target` 下临时文件不入库）。

## 10. 复现命令速查

```powershell
# 单元测试（需要 Docker 跑 Testcontainers）
cd backend; mvn -q test

# 本机 compose（默认配置：Redis 缓存+限流、local 存储）
$env:APP_PORT="18080"; $env:DASHSCOPE_API_KEY=[Environment]::GetEnvironmentVariable('DASHSCOPE_API_KEY','User')
docker compose -f backend/docker-compose.yml up -d --build

# 冒烟（健康/静态/搜索/上传/问答/会话/删除等）
# 脚本与结果见 C:\Users\22563\AppData\Local\Temp\gkb-retest\verify.py、verify-result-*.json

# 压测
python scripts/loadtest.py --base-url http://localhost:18080 --mode search --concurrency 5 --total 50
python scripts/loadtest.py --base-url http://localhost:18080 --mode chat --concurrency 2 --total 20
python scripts/loadtest.py --base-url http://localhost:18080 --rate-limit-test --chat-limit 20

# 前端构建
cd frontend; pnpm install; pnpm build
```
