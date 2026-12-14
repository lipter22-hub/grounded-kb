# 知源知识库（Grounded KB）

面向文档的检索增强问答平台：文档解析、混合检索、Rerank、引用溯源、多轮会话与 Query Rewrite、Redis 答案缓存、轻量 Agent 工具调用、可观测性与效果评测。

> 目标不是“接一个大模型接口”，而是把文档进入知识库到回答有依据这条链路做完整，并能用指标证明检索质量。

> 仓库已拆分为 `backend/`（本目录）与 `frontend/` 同级；**以下所有命令均在本目录（`backend/`）下执行**（Docker 构建命令除外，见「Docker / Compose / CI / 压测」）。

> **当前状态（P0–P3 完成态）**：本轮已完成 P0 部署与 CI、P1 多轮会话 + Query Rewrite + Redis 答案缓存、P2 可观测性、P3 轻量 Agent，以及限流升级（Redis 滑窗 + 内存回退）、本地存储、文档删除。`mvn test` 全量 **46 个测试类 / 346 用例 / 0 失败 / 0 错误 / 3 跳过**（跳过项：`EvaluationTest` 与 `OssFileStorageSmokeTest`×2，需真实凭证/Docker 与显式开关；Agent 拒答规则更新后新增用例，精确总数以 `VERIFICATION.md` 为准）。真实模型工具调用与 Docker 端到端验收以实际环境为准，见文末「已知限制与后续改进」。

## 技术栈

- Java 21 / Spring Boot 3.5.16 / Maven
- PostgreSQL 17 + pgvector（向量检索；Compose 镜像 `pgvector/pgvector:pg17`）
- Flyway 迁移（V1–V4 文档/切块/评测 + `V5__conversation.sql` 会话与消息）
- 阿里云 OSS（对象存储，可选；保存文档原件）**或** 本地磁盘存储（`STORAGE_TYPE=local`，默认演示方案）
- 阿里云百炼 DashScope：
  - Embedding：`qwen3.7-text-embedding`（1024 维）
  - Rerank：`qwen3.7-text-rerank`（精排）
  - LLM：`qwen3.7-flash`（OpenAI 兼容接口，SSE 流式输出；Agent 需模型支持 `tools` / `tool_calls`，以实测为准）
- BM25 关键词召回（应用层实现，CJK 单字 + 相邻二元组分词）
- Redis 7（答案缓存 + 分布式滑动窗口限流，可选，默认可关闭）
- 可观测性：Micrometer + Prometheus registry、Spring Boot Actuator、`X-Trace-Id` + MDC 日志
- 测试：JUnit 5 + Mockito + MockMvc + Testcontainers（`pgvector/pgvector:pg17`、`redis:7-alpine`）
- 部署：多阶段 `Dockerfile`、`docker-compose.yml`（postgres + redis + app）、GitHub Actions CI、`scripts/loadtest.py` 压测
- Vue 3 + Vite（管理界面，位于仓库 `frontend/`）

## 当前进度

- [x] Day 0：项目骨架、健康检查、PostgreSQL + pgvector 编排
- [x] Day 1：文档上传、元数据表结构
- [x] Day 2：文档解析与 Chunk
- [x] Day 3：Embedding 与向量索引
- [x] Day 4：向量 + BM25 混合召回（`POST /api/search`，RRF 融合）
- [x] Day 5：Rerank、引用溯源、SSE 问答与拒答
- [x] Day 6：评测集与指标（`eval/questions.jsonl` + 三组策略对比）
- [x] Day 7：限流、异常处理、任务状态
- [x] Day 8：Vue 3 + Vite 前端（文档管理 / 知识问答 / 评测报告）与后端联调
- [x] Day 9：README/简历项目描述、面试防守（文档已按 P0–P3 完成态更新）
- [x] Day 10：演示脚本（`docs/DEMO.md` 已追加「演示脚本 v2（P0–P3）」）
- [x] P0 部署与 CI：`Dockerfile`（多阶段、非 root、HEALTHCHECK）、`docker-compose.yml`（postgres + redis + app）、`.dockerignore`、`.env.example`、`.github/workflows/ci.yml`、`scripts/loadtest.py`
- [x] P1 多轮会话 + Query Rewrite + 答案缓存：`V5__conversation.sql`、`ConversationService`、`ChatRequest.conversationId`、`GET /api/conversations/{id}`、`QaCacheService`（Redis）/`NoOpAnswerCache`
- [x] P2 可观测性：`TraceIdFilter`、`QaMetrics`（Micrometer 指标）、`/actuator/prometheus`、日志带 traceId。**未实现** LLM-as-judge / RAGAS 生成质量评测（见「已知限制」）
- [x] P3 轻量 Agent：`POST /api/agent/chat`、`knowledge_search` / `calculator` / `current_time` 三个工具、`max-steps=4`、引用去重全局重编号
- [x] 限流升级：`RateLimiter` 接口 + Redis Lua ZSET 滑动窗口 + 内存回退；本地存储 `LocalFileStorage`；文档删除 `DELETE /api/documents/{id}`

## 目录约定

```text
src/main/java/com/zhiyuan/kb/
├─ common/       # 通用响应、异常、TraceIdFilter、ratelimit（Redis 滑窗 / 内存滑窗）
├─ config/       # 配置装配（OSS、Embedding、Redis 缓存、会话、Agent、限流、存储等）
├─ storage/      # 文件存储抽象：OssFileStorage / LocalFileStorage（按 app.storage.type 切换）
├─ document/     # 文档上传、解析、切块、向量化管道、元数据、删除
├─ embedding/    # 向量化（DashScope 客户端）
├─ retrieval/    # 向量检索、BM25、RRF 融合、Rerank
├─ chat/         # 问答：多轮会话接入、Query Rewrite、缓存、引用、SSE
├─ conversation/ # 多轮会话：ConversationService / Controller / Repository
├─ cache/        # 答案缓存：AnswerCache / QaCacheService（Redis）/ NoOpAnswerCache
├─ agent/        # 轻量 Agent：AgentService / AgentController / tools（三个工具）
├─ metrics/      # QaMetrics（Micrometer 指标）
├─ evaluation/   # 评测报告只读接口（前端评测页）
└─ eval/         # 评测集与指标
```

## 本地启动

### 方式 A：Docker Compose 一键启动（推荐演示）

```powershell
cd backend
Copy-Item .env.example .env      # 至少填入 DASHSCOPE_API_KEY=sk-...
docker compose up -d --build
# 浏览器打开 http://localhost:8080
```

- 默认本地存储（`STORAGE_TYPE=local`、`OSS_ENABLED=false`），**无需 OSS 凭据**；上传原件持久化到卷 `grounded_data:/app/data`；
- 默认启用 Redis（`REDIS_ENABLED=true`，缓存 + 分布式限流），Redis 不可用时应用自动降级；
- Compose 只读取 `backend/.env`；也可在 shell 里导出 `DASHSCOPE_API_KEY`；
- 端口被占用：`$env:APP_PORT=18080; docker compose up -d --build`（Bash：`APP_PORT=18080 docker compose up -d --build`）；
- 拉不动 Docker Hub 时覆盖基础镜像/源：`DOCKER_NODE_IMAGE`、`DOCKER_MAVEN_IMAGE`、`DOCKER_JRE_IMAGE`、`NPM_REGISTRY`、`MAVEN_MIRROR_URL`（可写进 `backend/.env`）；
- 清理：`docker compose down`（保留卷）；`docker compose down -v`（删除卷，慎用）。

> Docker 镜像构建、Compose 启动与容器端到端验收的实际结论以部署环境记录为准（本机 Docker Hub 直连可能超时）；构建/启动命令与验收步骤见「Docker / Compose / CI / 压测」及 `docs/DEMO.md` 演示脚本 v2。

### 方式 B：本地开发启动

启动前先配置密钥（**都不要提交到 Git**）：

1. `DASHSCOPE_API_KEY`：阿里云百炼控制台创建的 API Key（`sk-` 开头），Embedding / Rerank / LLM 共用；
2. 仅当使用 OSS 时需要：`ALIYUN_OSS_ACCESS_KEY_ID` / `ALIYUN_OSS_ACCESS_KEY_SECRET`（RAM 子账号，仅授予 `grounded-kb` bucket 的读写权限，不要用主账号 AK）。**本地存储无需 OSS 凭据**。

```powershell
# 依赖：PostgreSQL + pgvector（必需）、Redis（可选）
docker compose up -d postgres redis

$env:DASHSCOPE_API_KEY = "sk-..."
# 本地存储（application.yml 默认是 OSS，本地开发需显式切 local）：
$env:STORAGE_TYPE = "local"; $env:OSS_ENABLED = "false"
# 可选：启用 Redis 答案缓存 + Redis 限流：
$env:REDIS_ENABLED = "true"

mvn spring-boot:run
curl http://localhost:8080/health
```

Windows 也可设为系统环境变量后**重启 IDEA/终端**使其生效。Bash 写法：`export DASHSCOPE_API_KEY=...` 等。

默认配置：数据库 `jdbc:postgresql://localhost:5432/grounded_kb`（`DB_URL` / `DB_USER` / `DB_PASSWORD`，默认 `grounded` / `grounded`）；端口 `${SERVER_PORT:8080}`；Redis `localhost:6379`（`SPRING_DATA_REDIS_HOST/PORT`，仅 `REDIS_ENABLED=true` 时真正访问）。

预期 `/health` 返回：

```json
{"status":"UP","service":"grounded-kb"}
```

上传文档（支持 `pdf` / `docx` / `txt` / `md`，单文件不超过 20MB）：本地存储时原件写入 `app.storage.local-path`（默认 `data/documents`，key 形如 `2026/12/14/<uuid>.<ext>`）；OSS 模式下保存到 OSS 的 `documents/` 前缀下，数据库仅保存对象 key。

```bash
curl -F "file=@README.md" http://localhost:8080/api/documents
```

预期返回：

```json
{"code":200,"message":"success","data":{"id":1,"originalName":"README.md","status":"UPLOADED"}}
```

上传成功后异步执行「解析 → 切块 → 写入 `document_chunk` → 向量化写 `embedding`」，文档状态按
`UPLOADED → PARSING → CHUNKED → EMBEDDED` 流转；解析或向量化失败则变 `FAILED` 并写入 `error_message`，可手动重新触发。每次解析/向量化/重解析/删除成功或失败都会 bump 缓存版本（见「答案缓存」）。

### 文档接口

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/documents` | 上传文档（multipart，字段 `file`） |
| GET | `/api/documents` | 文档列表（含状态与 chunk 数） |
| GET | `/api/documents/{id}` | 文档详情 |
| GET | `/api/documents/{id}/chunks?page=1&size=50` | 分页查看切块（`size` 1~100） |
| POST | `/api/documents/{id}/parse` | 手动重新触发解析与向量化（仅 `UPLOADED`/`FAILED` 状态允许，否则 409） |
| GET | `/api/documents/summary` | 各状态文档数量汇总（`byStatus`，前端状态卡片/排查用） |
| DELETE | `/api/documents/{id}` | 删除文档：删 `document_chunk` + `document` 行 + 本地/OSS 原件 + bump 缓存版本；不存在返回 404；成功返回 `{"code":200,"message":"success","data":null}` |

```bash
curl -F "file=@README.md" http://localhost:8080/api/documents   # 上传，返回 id
curl http://localhost:8080/api/documents/1                       # 看状态与 chunk 数
curl "http://localhost:8080/api/documents/1/chunks?page=1&size=10"  # 看切块内容
curl -X DELETE http://localhost:8080/api/documents/1             # 删除（前端暂无按钮，仅后端 API）
```

删除实现说明（以 `DocumentService.deleteDocument` 为准）：在事务内按「删 chunk → 删 document 行 → 静默删本地/OSS 原件（失败只记 warn，不影响 DB 删除）→ bump 缓存版本」执行；删除与正在进行的异步解析并发时，异步任务后续切块写入可能因外键失败、状态更新可能影响 0 行（均不报错），失败信息只落日志，不会把已删除文档写回。

### 检索接口

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/search` | 混合召回：向量 + BM25，RRF 融合后返回 top-k |

```bash
curl -X POST http://localhost:8080/api/search -H "Content-Type: application/json" \
  -d '{"query":"Recall@k 和 MRR 怎么计算","topK":5}'
```

- 请求字段：`query` 必填（≤500 字）；`topK` 默认 5（夹到 1~20）；`candidates` 为每路召回数量，默认 20（夹到 1~100）；
- 响应每条含 `documentName`/`chunkIndex`/`heading`/`content`，以及两路原始分数与名次（`vectorScore`/`vectorRank`、`keywordScore`/`keywordRank`）和 `fusedScore`，可直接用于「检索证据」面板；
- 向量召回走 pgvector 余弦距离（`<=>`）；关键词召回为**应用层 BM25**（K1=1.2、B=0.75）。原因是 PostgreSQL 自带全文检索缺少中文分词、`pg_trgm` 对中文区分度不足（实测 `word_similarity` 对无关文本也接近 0.5）；数据规模变大后应换 zhparser 或 Elasticsearch；
- 融合使用 RRF：`fusedScore = Σ 1/(k + rank)`，默认 `k=60`，按 `fusedScore` 降序、`chunkId` 升序返回。

### 问答接口

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/chat` | 同步问答：会话/缓存/改写 → 检索 → Rerank → LLM，返回答案、引用、会话 id、改写问题与缓存标记 |
| POST | `/api/chat/stream` | SSE 流式问答：`meta` → `token` → `done`（命中缓存时 `token` 只有一整段答案） |
| GET | `/api/conversations/{id}` | 加载会话历史（`conversationId`、`summary`、`messages[]`）；不存在返回 404；会话功能关闭时该接口不装配（404） |

```bash
# 单轮同步：一次请求拿到完整答案与引用
curl -X POST http://localhost:8080/api/chat -H "Content-Type: application/json" \
  -d '{"question":"Recall@k 和 MRR 怎么计算","topK":5}'

# 多轮：首轮返回 conversationId，后续追问带上它（值以实际返回为准）
curl -X POST http://localhost:8080/api/chat -H "Content-Type: application/json" \
  -d '{"question":"它部署时需要设置哪些环境变量？","conversationId":"1"}'

# 流式：观察事件流
curl -N -X POST http://localhost:8080/api/chat/stream -H "Content-Type: application/json" \
  -d '{"question":"部署需要设置哪些环境变量","conversationId":"1"}'

# 加载会话历史
curl http://localhost:8080/api/conversations/1
```

- 请求字段：`question` 必填（≤500 字）；`topK` 默认 5（夹到 1~10）；`conversationId` 可选（会话开启时建议不传或传上次返回的 id；未带/非法/不存在的 id 会由后端新建会话并在响应中返回真实 id）；
- 同步响应字段：`question`、`refused`（是否拒答）、`answer`、`citations[]`（`index` 即答案里的 `[n]` 编号，含 `documentName`/`chunkIndex`/`heading`/`content`）、`latencyMs`、`conversationId`（字符串或 `null`）、`rewrittenQuery`（触发改写时为新问题，否则 `null`）、`cached`（是否命中答案缓存）；
- 处理链路：会话准备（`getOrCreate` + 加载历史拼 `historyPrompt`）→ 缓存查询（键 = 原问题 + `historyPrompt` + `topK`）→ 命中则直接回放（不检索、不调 Embedding/Rerank/LLM，但仍写会话消息）→ 未命中则 Query Rewrite（有历史且开启改写）→ 向量 + BM25 召回各取 `retrieval-candidates` 条 → RRF 融合 → **Rerank 精排（`qwen3.7-text-rerank`）取 top-k** → 编号 `[1]..[n]` 拼进 prompt → LLM 只允许引用传入编号 → 写缓存（拒答也缓存）与会话消息（可能触发摘要）；
- **拒答两条路径**：① Rerank 最高分 < `app.chat.min-score`（默认 0.2）或没有候选 → 直接拒答、不调用 LLM；② 模型自己输出拒答文案（`知识库中未找到相关内容。`）→ `refused` 归为 true，避免「答了不知道却标记已回答」；
- **多轮与改写**：会话开启（`app.conversation.enabled=true`，默认）时每次问答都会落到一个会话；`rewrite-enabled=true` 且有历史时调用 LLM 把追问改写成独立问题，失败/空/与原文相同则回退原问题并将 `rewrittenQuery` 置为 `null`。详见「多轮会话与 Query Rewrite」；
- **SSE 事件协议**：

| event | data（JSON） | 说明 |
|---|---|---|
| `meta` | `{"refused":false,"citations":[...],"conversationId":"1","rewrittenQuery":null,"cached":false}` | 会话/缓存/检索完成后发出；命中缓存时为 `cached=true`、`rewrittenQuery=null`，前端可先渲染引用来源 |
| `token` | `{"delta":"回"}` | 答案逐字增量；命中缓存时只有一个 `token`，`delta` 为整段答案；拒答时 `delta` 为拒答文案 |
| `done` | `{"answer":"完整答案","refused":false,"citations":[...],"latencyMs":7487,"conversationId":"1","rewrittenQuery":null,"cached":false}` | 结束事件（`cached=true` 表示缓存回放；`conversationId` 为字符串形式，避免 JS 大整数精度问题） |
| `error` | `{"message":"..."}` | 生成失败以 `error` 事件收尾（不再发 `done`）；客户端断开不推 `error`，仅记日志并停止消费模型流 |

> 前端用 `fetch + ReadableStream` 读取即可（原生 `EventSource` 只支持 GET，本项目问答是 POST + JSON 请求体）。
> SSE 命中缓存时事件为 `meta` → 单个 `token`（整段答案）→ `done`；未命中时为 `meta` → 多个 `token` → `done`。`done` 之后再写缓存与会话（含可能的摘要生成），不拖慢客户端收尾。

### 多轮会话与 Query Rewrite（P1）

**表结构**（`src/main/resources/db/migration/V5__conversation.sql`）：

- `conversation`（`id BIGSERIAL`、`summary`、`summarized_until`、`created_at`、`updated_at`）与 `chat_message`（`id BIGSERIAL`、`conversation_id FK → conversation.id ON DELETE CASCADE`、`role`(user/assistant)、`content`、`citations`(JSONB)、`refused`、`cached`、`rewritten_query`、`created_at`；`idx_chat_message_conversation` 索引）。

**配置**（`application.yml`）：

```yaml
app:
  conversation:
    enabled: ${CONVERSATION_ENABLED:true}                       # 关闭后退化为单轮问答
    max-history-messages: ${CONVERSATION_MAX_HISTORY_MESSAGES:6} # 拼进 prompt 的最近消息条数（1 轮 = 2 条；夹到 1~50）
    summary-threshold: ${CONVERSATION_SUMMARY_THRESHOLD:8}      # 未摘要消息达到该条数时触发摘要压缩
    summary-keep: ${CONVERSATION_SUMMARY_KEEP:4}                # 摘要后保留的最近原文消息条数
    rewrite-enabled: ${CONVERSATION_REWRITE_ENABLED:true}       # 是否启用 Query Rewrite
```

**行为**：

- **会话创建**：`app.conversation.enabled=true` 时，请求未带 `conversationId`（null/空白）或带的是非法/不存在 id 时，由 `ConversationService.getOrCreate` 新建会话并返回真实 `id`；`conversationId` 在响应 / `meta` / `done` 中返回（字符串形式）。只有 `enabled=false` 才退化为单轮（不建会话、不 append、不改写）。
- **历史拼接**：`loadHistory` 把 `conversation.summary` 与最近 `max-history-messages` 条消息拼成 `historyPrompt`（带「用户/助手」角色前缀；`summary` 作为较早对话的摘要）；会话读写/摘要失败只记 warn，不阻断问答主流程。
- **摘要触发**：每次问答追加 user + assistant 两条消息后调用 `maybeSummarize`；当 `summarized_until` 之后的未摘要消息数 ≥ `summary-threshold`（默认 8）时，把较早的消息（保留最近 `summary-keep` 条原文）连同已有摘要交给 LLM，压缩成 300 字以内的新摘要写回 `conversation.summary`，并把 `summarized_until` 推进到最后一条被摘要的消息 id。摘要调用失败只记日志；`app.chat.enabled=false` 时跳过摘要生成，历史读写照常。摘要输入截断到 8000 字符以内。
- **历史消息内容**：追加的 assistant 消息带答案、`citations`、`refused`、`cached`、`rewrittenQuery`；`GET /api/conversations/{id}` 返回 `conversationId`、`summary`、`messages[]`（`role`/`content`/`citations`/`createdAt`，assistant 消息还带 `refused`/`cached`/`rewrittenQuery`；`NON_NULL` 序列化）。`conversationId` 在会话详情中为数字，在问答响应/SSE 中为字符串。
- **Query Rewrite**：仅当 `conversationId != null`、`historyPrompt` 非空且 `rewrite-enabled=true` 时，调用 LLM 把当前追问结合历史改写为独立可检索的问题；改写结果仅在非空且与原文不同时生效。失败/空/相同 → 回退原问题，`rewrittenQuery=null`（不报错）。改写只影响检索与生成用的 `effectiveQuestion`，写入会话的 user 消息仍是用户原问题。
- **缓存与改写的顺序**：缓存查询在 Query Rewrite **之前**，所以键使用「用户原问题 + `historyPrompt` + `topK`」，而不是改写后的问题（见下节）。

### 答案缓存（Redis，P1）

| 项 | 说明 |
|---|---|
| 生效条件 | `app.redis.enabled=true`（`REDIS_ENABLED=true`）时装配 `QaCacheService`；默认 `false` 时装配 `NoOpAnswerCache`（不缓存、不依赖 Redis） |
| 答案键 | `kb:answer:{version}:{sha256hex(question + "\n" + historyPrompt + "\n" + topK)}`（`question` 为用户原问题；`historyPrompt` 为空时按空串参与哈希） |
| 版本键 | `kb:cache:version`（`INCR` 自增，初始按 `0` 处理）；键中的 `version` 取当前版本 |
| TTL | 正常答案 `app.cache.ttl-seconds`（默认 3600s）；拒答 `app.cache.negative-ttl-seconds`（默认 60s）；配置 ≤0 时回落到 3600 / 60 |
| 命中行为 | 不调 Embedding / Rerank / LLM，直接回放 `answer`/`refused`/`citations`，响应 `cached=true`；**仍照常写会话消息**（`cached=true`）并按需触发摘要；同步与 SSE 行为一致（SSE：`meta` → 单 `token` → `done`） |
| 写入时机 | 正常生成（含拒答）完成后写入；拒答同样缓存（短 TTL，避免重复打模型/检索）；SSE 在 `done` 之后写缓存与会话 |
| 版本 bump | 文档解析/向量化/重解析/删除成功或失败都会 `INCR kb:cache:version`（`DocumentProcessingService` 与 `DocumentService.deleteDocument`）；版本变化后旧键不再被命中，靠 TTL 自然过期（不主动扫删） |
| 降级 | Redis 不可用/超时：`get` 记 warn 并按未命中继续；`put`/`bumpVersion` 吞异常只记 warn；问答与删除主流程都不失败 |
| 未实现 | `app.cache.lock-ttl-ms`（默认 5000）与 `app.cache.lock-wait-ms`（默认 800）为**预留配置**；**未实现**分布式防击穿锁（并发未命中时可能重复调用模型/检索），见「已知限制与后续改进」 |

```yaml
app:
  redis:
    enabled: ${REDIS_ENABLED:false}          # 总开关：缓存 + Redis 限流；Redis 不可用时自动降级
  cache:
    ttl-seconds: ${CACHE_TTL_SECONDS:3600}
    negative-ttl-seconds: ${CACHE_NEGATIVE_TTL_SECONDS:60}
    lock-ttl-ms: ${CACHE_LOCK_TTL_MS:5000}   # 预留，未实现防击穿锁
    lock-wait-ms: ${CACHE_LOCK_WAIT_MS:800}  # 预留
spring:
  data:
    redis:
      host: ${SPRING_DATA_REDIS_HOST:localhost}
      port: ${SPRING_DATA_REDIS_PORT:6379}
      timeout: 2s
      connect-timeout: 2s
```

> 为什么键里含 `historyPrompt`：缓存查询发生在 Query Rewrite 之前（省一次 LLM 调用），而同一句追问在不同会话上下文里含义不同（比如「它怎么部署」），必须把历史上下文纳入键，避免跨会话串答；`historyPrompt` 由 `summary` + 最近消息决定，对话推进后键随之变化，不会复用上一轮的旧答案。

### 轻量 Agent 模式（P3）

| 项 | 说明 |
|---|---|
| 接口 | `POST /api/agent/chat`；请求 `{"question":"...","topK":5}`（`question` 必填，≤500 字；`topK` 不传取 `app.chat.top-k`，夹到 1~10） |
| 响应 | `{"answer":"...","refused":false,"citations":[...],"steps":[{"step":1,"tool":"knowledge_search","input":"{...}","output":"..."}],"latencyMs":1234}`（字段以 `AgentResponse` / `AgentStep` 为准） |
| 循环 | ReAct 式工具循环，最多 `app.agent.max-steps` 轮（默认 4，上限 20）；每轮把 `tools` schema 与消息历史传给 `LlmClient.completeWithTools`（DashScope 兼容 `/chat/completions` 的 `tools`/`tool_calls`）；模型返回 `tool_calls` 则执行工具并回填 `tool` 消息，直到模型给出最终文本或无工具调用或达上限 |
| 工具：`knowledge_search` | 参数 `query`（必填）、`topK`（可选，默认 5，夹到 1~10）；复用混合检索 + Rerank + 引用构建，返回 JSON `{query,total,citations:[{index,chunkId,documentId,documentName,chunkIndex,heading,content}],summary}`；`candidates` 取 `app.chat.retrieval-candidates`，融合条数 `min(50, max(topK, candidates))`；**相关性门槛**与 `ChatService.shouldRefuse` 一致：Rerank 生效看 `app.chat.min-score`、降级看 `app.chat.min-vector-score`，不达标→输出 `{...,"total":0,"citations":[],"summary":"","note":"未检索到与查询相关的知识库内容…"}`（弱相关片段不作引用，知识库外问题落档③拒答） |
| 工具：`calculator` | 参数 `expression`（必填，≤200 字符）；递归下降解析，仅接受数字、小数点、`+ - * /`、括号与空白，其它字符报错；除 0/NaN/Infinity 报错；结果整数不带小数点、小数用十进制（避免科学计数法），`-0` 归一为 `0` |
| 工具：`current_time` | 无参数；返回 `yyyy-MM-dd HH:mm:ss`（`Asia/Shanghai`） |
| 引用处理 | 从 `knowledge_search` 结果解析 `citations`，按 `chunkId` 去重、按首次出现顺序全局重编号 `1..n`，并把空引用/编号不一致的 JSON 改写后回传模型；最终答案中的 `[n]` 对应 `citations[].index`。有引用时：优先采用模型最后一次有效文本，若缺 `[n]` 标记则追加「引用来源：[n] 文档名；…」；若模型最终文本为空/只给拒答文本/循环结束未收敛，则用检索片段拼兜底答案（每段截断 160 字） |
| 拒答判定（三档） | ① **有知识库引用**（`knowledge_search` 返回非空）→ `refused=false`，按上面的引用处理规则给出 answer；② **无引用但非检索工具成功**（`calculator`/`current_time` 等输出不以 `错误：` 开头）且模型给出有效最终文本 → `refused=false`，`answer=模型最终文本`，`citations=[]`（计算/时间类问题不需要知识库依据）；③ **其余情况**（未调任何工具直接作答、`knowledge_search` 未返回任何引用、工具全部失败/参数非法、模型只给拒答文本或空文本、LLM 首轮失败）→ `refused=true`，`answer=知识库中未找到相关内容。`。工具异常转成 `错误：...` 文本回传给模型，不中断循环（`knowledge_search` 失败不计入引用） |
| 约束 | **不写会话记录**（不落 `chat_message`、不参与多轮历史与改写）、**不做流式**、**不持久化步骤**；`app.agent.enabled=false` 时 `AgentController`/`AgentService` 不装配（接口 404）；`app.chat.enabled=false` 时 Agent 返回 503（`Agent 模式不可用：未启用大模型服务（app.chat.enabled=false）`） |
| 模型要求 | 需使用支持工具调用的模型（如 `qwen3.7-flash`，**以实测为准**）；若模型不支持 `tools` 返回 400，`AgentService` 捕获 LLM 异常后结束循环并按三档规则拒答（日志 warn，`steps` 可能为空，不透传 400），需在 `app.chat.model` / `CHAT_MODEL` 切换模型。当前未做「模型不支持 tools」的自动回退 |

```yaml
app:
  agent:
    enabled: ${AGENT_ENABLED:true}
    max-steps: ${AGENT_MAX_STEPS:4}                       # ≤0 时回落 4，超过 20 夹到 20
    tool-output-max-chars: ${AGENT_TOOL_OUTPUT_MAX_CHARS:300}  # 写入 steps 的 output 截断长度（≤0 回落 300）
```

示例：

```bash
curl -X POST http://localhost:8080/api/agent/chat -H "Content-Type: application/json" \
  -d '{"question":"知识库里 RRF 的 k 默认是多少？(3+5)*2/4 等于几？","topK":5}'
```

> 说明：Agent 的 System Prompt 要求先调用 `knowledge_search`、只依据检索资料回答、用 `[n]` 引用、资料不足时输出拒答文案；`calculator`/`current_time` 用于计算与时间类问题。**拒答按三档判定**（有引用 → 正常回答；无引用但非检索工具成功且有有效最终文本 → 正常回答、`citations=[]`；其余 → 固定拒答文案），不是「无引用即拒答」。Agent 的步骤数、是否拒答都会记入 Micrometer 指标（`kb.agent.steps`、`kb.qa.*`）。

### 可观测性（P2）

**TraceId**（`common/TraceIdFilter`，最高优先级，先于限流过滤器）：

- 每个 HTTP 请求确定一个 traceId：请求头 `X-Trace-Id` 合法（非空、长度 1~64、仅 `A-Za-z0-9._-`）时复用；否则生成 32 位 hex（UUID 去 `-`）；
- 写入 SLF4J MDC（key `traceId`）与响应头 `X-Trace-Id`；请求结束清理 MDC；**429 响应也带** `X-Trace-Id`（traceId 在限流之前生成）；
- 日志 pattern：`%5p [%X{traceId:-}]`（`application.yml` 的 `logging.pattern.level`），每行日志自动带 traceId；限流日志 `触发限流 ip=..., path=..., group=..., limit=.../...s` 也带 traceId。

**Micrometer 指标**（`metrics/QaMetrics`，`micrometer-registry-prometheus`）：

| 指标名 | 类型 | 标签 | 说明 |
|---|---|---|---|
| `kb.qa.requests` | Counter | `mode`（sync/stream/agent）、`refused`（true/false）、`cached`（true/false） | 问答请求次数；同步/流式/Agent 分别计数 |
| `kb.qa.latency` | Timer | `mode` | 问答端到端耗时（毫秒） |
| `kb.qa.cache` | Counter | `result`（hit/miss） | 缓存命中/未命中（仅 Redis 缓存启用时实际命中） |
| `kb.agent.steps` | Summary | — | 每次 Agent 请求执行的工具步数 |
| `kb.rate_limit.rejected` | Counter | `group`（chat/default） | 限流拒绝次数 |

**Actuator**（`management.endpoints.web.exposure.include: health,info,metrics,prometheus`）：

```bash
curl http://localhost:8080/actuator/health          # 健康检查（/health 为业务健康接口，容器 HEALTHCHECK 用 /health）
curl http://localhost:8080/actuator/prometheus      # Prometheus 文本格式指标
curl http://localhost:8080/actuator/metrics/kb.qa.requests
```

`management.endpoint.health.show-details` 为关闭状态（不向匿名访问者暴露数据源/磁盘等健康细节）。`/actuator/info` 可用但未额外填充构建信息。

### 本地存储与 OSS 切换

| 配置 | 默认 | 说明 |
|---|---|---|
| `app.storage.type` / `STORAGE_TYPE` | `oss`（`application.yml`）；Docker 镜像与 Compose 默认 `local` | `local`：`LocalFileStorage`；`oss`：`OssFileStorage`；两者互斥 |
| `app.storage.local-path` / `STORAGE_LOCAL_PATH` | `data/documents`（本地）；`/app/data/documents`（镜像/Compose） | 本地存储根目录（相对路径按进程工作目录解析） |
| `app.oss.enabled` / `OSS_ENABLED` | `true`（`application.yml`）；镜像与 Compose 为 `false` | OSS 关闭时无需 OSS 凭据；本地存储演示时请同时设 `OSS_ENABLED=false` |
| `app.oss.*` / `OSS_ENDPOINT`、`OSS_BUCKET`、`ALIYUN_OSS_ACCESS_KEY_ID`、`ALIYUN_OSS_ACCESS_KEY_SECRET`、`OSS_BUCKET` | `https://oss-cn-beijing.aliyuncs.com`、`grounded-kb`、空 | OSS 模式使用；bucket 默认 `grounded-kb`，key 前缀 `documents/` |

**本地存储语义**（与 OSS 对齐）：`store` 生成 key `yyyy/MM/dd/<uuid>.<小写扩展名>`（扩展名白名单 `^[a-z0-9]{1,16}$`，非法时省略扩展名），自动建父目录，写失败 → 500 `文件存储失败，请稍后重试`；`open` 不存在 → 404 `文件不存在: {key}`；`delete` 不存在视为成功，失败只 warn；key 校验拒绝空/`\0`/绝对路径/盘符/`..`/规范化后越出根目录的路径（400 `非法的文件路径`），防路径穿越。

切换回 OSS：设置 `STORAGE_TYPE=oss`、`OSS_ENABLED=true` 与 OSS 凭据（`ALIYUN_OSS_ACCESS_KEY_ID` / `ALIYUN_OSS_ACCESS_KEY_SECRET`，可选 `OSS_ENDPOINT`/`OSS_BUCKET`）。旧文档中 OSS 的文档接口、上传与引用链路保持不变；OSS 冒烟测试默认跳过（`-Doss.smoke=true` + 真实凭据）。

### Docker / Compose / CI / 压测（P0）

**镜像**（`backend/Dockerfile`，多阶段，构建上下文为仓库根目录）：

- `frontend-build`：`node:20-alpine`（`ARG NODE_IMAGE`），`corepack` 启用 `pnpm@10.30.3`，执行 `pnpm install --frozen-lockfile` + `pnpm build`（可用 `ARG NPM_REGISTRY` 覆盖 npm 源；无 pnpm 时回退 npm）；
- `backend-build`：`maven:3.9-eclipse-temurin-21`（`ARG MAVEN_IMAGE`），先复制 `pom.xml` 做依赖层缓存（`dependency:go-offline`），再复制 `src/main` 与 `eval/report.json` 执行 `mvn -B -ntp -DskipTests package`（镜像构建不跑测试，测试由 CI/本地 `mvn test` 负责）；可用 `ARG MAVEN_MIRROR_URL` 配置 Maven 镜像；
- `runtime`：`eclipse-temurin:21-jre-alpine`（`ARG JRE_IMAGE`），非 root 用户 `app`，`/app/app.jar`、`/app/frontend/dist`、`/app/data/documents`；`HEALTHCHECK` 每 15s `wget -qO- http://127.0.0.1:8080/health`（start-period 60s）；`ENTRYPOINT java -XX:MaxRAMPercentage=75.0 -jar /app/app.jar`；默认 ENV `STORAGE_TYPE=local`、`OSS_ENABLED=false`、`SPRING_WEB_RESOURCES_STATIC_LOCATIONS=file:/app/frontend/dist/,classpath:/static/`、`STORAGE_LOCAL_PATH=/app/data/documents`、`TZ=Asia/Shanghai`。

```powershell
# 在仓库根目录构建（等价于 compose 的 app 构建）
docker build -f backend/Dockerfile -t grounded-kb-app .
```

**Compose**（`backend/docker-compose.yml`，`name: grounded-kb`）：`postgres`（`pgvector/pgvector:pg17`、5432、`grounded_pgdata`、`pg_isready` 健康检查）、`redis`（`redis:7-alpine`、AOF、6379、`grounded_redisdata`、`redis-cli ping` 健康检查）、`app`（`depends_on` 两个服务 `service_healthy`；`${APP_PORT:-8080}:8080`；`REDIS_ENABLED=true`、`STORAGE_TYPE=local`、`STORAGE_LOCAL_PATH=/app/data/documents`、`OSS_ENABLED=false`、`DASHSCOPE_API_KEY=${DASHSCOPE_API_KEY:-}`、`DB_URL=jdbc:postgresql://postgres:5432/grounded_kb` 等；卷 `grounded_data:/app/data`）。镜像覆盖变量：`DOCKER_NODE_IMAGE`、`DOCKER_MAVEN_IMAGE`、`DOCKER_JRE_IMAGE`、`NPM_REGISTRY`、`MAVEN_MIRROR_URL`（见 `backend/.env.example` 与 compose 注释）。

**CI**（`.github/workflows/ci.yml`）：`push`/`pull_request` 到 `main` 触发，`backend`（Temurin 21 + `mvn -B -ntp -f backend/pom.xml test`，失败上传 surefire 报告）、`frontend`（Node 20 + pnpm 10.30.3：`pnpm install --frozen-lockfile` + `pnpm build`）、`docker`（依赖前两者，`docker build --file backend/Dockerfile --tag grounded-kb-app:ci .`）。`EvaluationTest`、`OssFileStorageSmokeTest` 不在 CI 默认执行。

**压测**（`scripts/loadtest.py`，纯标准库，位于仓库根 `scripts/`，在仓库根或任意目录执行均可；默认 `--base-url http://127.0.0.1:8080`，题目默认取 `backend/eval/questions.jsonl` 中 `should_refuse=false` 的题轮转）：

```powershell
python scripts/loadtest.py --help
python scripts/loadtest.py --mode chat --concurrency 5 --total 20 --spoof-ip
python scripts/loadtest.py --mode search --concurrency 10 --total 100 --spoof-ip
python scripts/loadtest.py --rate-limit-test --chat-limit 20
```

- 常用参数：`--mode chat|search`、`--concurrency`（默认 5）、`--total`（默认 20）、`--top-k`（默认 5）、`--candidates`（search，默认 20）、`--timeout`（默认 180.0s）、`--questions-file`、`--seed`（42）、`--output`（默认 `scripts/loadtest-report.json`，同时生成同名 `.md` 摘要）；
- `--spoof-ip` 给每个请求带随机 `X-Forwarded-For` 规避限流（`RateLimitFilter` 信任该头首个 IP）——仅用于压测/演示，生产需置于可信代理后；
- `--rate-limit-test`：同一 IP 连发 `chat-limit + 5` 次 `/api/chat`，校验前 `chat-limit` 次放行、之后 429 且带 `Retry-After`；`--chat-limit` 需与服务端 `RATE_LIMIT_CHAT_LIMIT`（默认 20）一致；通过返回 0、失败 1，参数错误 2；压测模式正常结束返回 0；
- 需要真实 `DASHSCOPE_API_KEY`（chat 模式会真实调用模型）；QPS/P95 是压测观察值，依赖本机环境、并发与模型响应速度，不作为固定指标宣称。

### 问答与 Rerank 配置

```yaml
app:
  rerank:
    enabled: ${RERANK_ENABLED:true}
    # 默认公共 DashScope 端点；使用个人工作空间网关时用环境变量覆盖（工作空间域名不入库）
    base-url: ${RERANK_BASE_URL:https://dashscope.aliyuncs.com}
    model: ${RERANK_MODEL:qwen3.7-text-rerank}
    top-n: ${RERANK_TOP_N:5}
  chat:
    enabled: ${CHAT_ENABLED:true}
    base-url: ${CHAT_BASE_URL:https://dashscope.aliyuncs.com/compatible-mode/v1}
    model: ${CHAT_MODEL:qwen3.7-flash}
    min-score: ${CHAT_MIN_SCORE:0.2}                # Rerank 最高分低于该值直接拒答、不调 LLM
    min-vector-score: ${CHAT_MIN_VECTOR_SCORE:0.2} # Rerank 降级时用向量分兜底判断是否拒答
    top-k: ${CHAT_TOP_K:5}
    retrieval-candidates: ${CHAT_RETRIEVAL_CANDIDATES:20}
```

工作空间网关地址形如 `https://ws-xxxx.cn-beijing.maas.aliyuncs.com`，用 `CHAT_BASE_URL` / `RERANK_BASE_URL` / `EMBEDDING_BASE_URL` 覆盖默认值（仓库不提交个人工作空间地址）。`app.evaluation.report-path` 默认 `eval/report.json`（相对 backend/ 工作目录），也支持 `classpath:` 前缀；文件不存在时接口自动回退到打包进 jar 的 `eval/report.json`。

Rerank 使用的是 DashScope 文本排序接口 `/api/v1/services/rerank/text-rerank/text-rerank`（工作空间地址 + 该路径），失败或关闭时自动降级为 RRF 排序结果，不影响问答可用性。

### 向量化配置

```yaml
app:
  embedding:
    base-url: ${EMBEDDING_BASE_URL:https://dashscope.aliyuncs.com/compatible-mode/v1}
    model: ${EMBEDDING_MODEL:qwen3.7-text-embedding}
    dimensions: 1024
    batch-size: 10
    api-key: ${DASHSCOPE_API_KEY:}
```

- 默认走 DashScope 公共兼容接口；使用阿里云百炼「按量付费」工作空间网关时用 `EMBEDDING_BASE_URL` 覆盖，模型 `qwen3.7-text-embedding` 返回 1024 维向量；
- 切换模型/端点只改配置（`EMBEDDING_BASE_URL`、`EMBEDDING_MODEL`）；若维度变化，需要新增 Flyway 迁移调整列并整库重算向量；
- 向量写入使用 `CAST(? AS vector)`；HNSW 余弦索引见 `V3__add_embedding_metadata.sql`。

### 限流（Day 7 → P0 升级）

**现状**：`RateLimitFilter` 按「客户端 IP + 接口分组」做滑动窗口限流——`/api/chat/**` 使用 `chat` 组（默认 20 次/60 秒），其余 `/api/**` 使用 `default` 组（默认 120 次/60 秒）。超限返回 HTTP 429、`Retry-After`（秒）、统一 `ApiResponse`（`{"code":429,"message":"请求过于频繁，请稍后再试","data":null}`），并带 `X-Trace-Id`；429 同时计入 `kb.rate_limit.rejected`（`group=chat|default`）。

- `app.rate-limit.redis-enabled`（默认继承 `app.redis.enabled`）：`true` 时使用 `RedisSlidingWindowRateLimiter`（Lua 脚本 + ZSET 滑动窗口，键 `kb:ratelimit:{group}:{clientIp}`，多实例共享计数）；Redis 异常自动回退内存 `SlidingWindowRateLimiter`；
- `false` 时使用内存 `SlidingWindowRateLimiter`（单机；每 64 次请求清扫过期 key，活跃 key 上限 1 万按最近活跃时间淘汰）；
- `RateLimiter` 接口统一 `tryAcquireWithRetryAfter(key, limit, window)` 语义，过滤器根据结果计算 `Retry-After`；
- IP 解析：优先取 `X-Forwarded-For` 首个地址，否则连接地址 `getRemoteAddr()`。**直接信任 `X-Forwarded-For` 仅适用于演示/可信代理后**，生产环境需在网关层清洗该头；
- 注意：`/api/agent/chat` 以 `/api/` 开头但**不**以 `/api/chat` 开头，因此按 `default` 组计数；`/api/chat/stream` 归 `chat` 组。

```yaml
app:
  rate-limit:
    enabled: ${RATE_LIMIT_ENABLED:true}
    window-seconds: ${RATE_LIMIT_WINDOW_SECONDS:60}
    default-limit: ${RATE_LIMIT_DEFAULT_LIMIT:120}   # /api/** 每分钟每 IP
    chat-limit: ${RATE_LIMIT_CHAT_LIMIT:20}          # /api/chat/** 单独更严
    redis-enabled: ${RATE_LIMIT_REDIS_ENABLED:${REDIS_ENABLED:false}}  # Redis 滑窗；失败回退内存
```

**统一异常兜底**：业务异常、上传超限 413、请求体错误 400、参数类型错误 400、方法不支持 405、媒体类型不支持 415、接口不存在 404、限流 429、未预期异常 500 都转换为统一 `{code,message,data}`，不向前端暴露堆栈。

**任务状态可查、失败可重试**：

- `GET /api/documents` / `GET /api/documents/{id}` 返回状态与 `errorMessage`；`GET /api/documents/summary` 返回各状态数量；
- 服务重启时，`StaleDocumentRecovery`（`ApplicationRunner`）把中断在 `UPLOADED`/`PARSING`/`CHUNKED` 的文档置为 `FAILED`，`errorMessage` 为「服务重启导致处理中断，请手动重新解析」，之后可调 `POST /api/documents/{id}/parse` 重跑；
- 已 `EMBEDDED`/`FAILED` 的文档不会被启动恢复误伤。

### 评测（Day 6）

评测集 `eval/questions.jsonl`：25 条（20 条可回答 + 5 条应拒答），覆盖格式/上传限制/状态机/重试/切块参数/OSS/技术选型/混合召回/RRF/Rerank/引用/评测指标等。

```bash
# 需要 DASHSCOPE_API_KEY 与 Docker；约 4~5 分钟（真实调用 Embedding + Rerank + LLM）
mvn test -Dtest=EvaluationTest -Deval.enabled=true
```

样例文档在 `samples/`：3 篇知识文档（product-guide / architecture / evaluation）+ 3 篇干扰文档（legacy-v0 / competitor-note / team-meeting，用于制造干扰命中）。运行后自动生成 `eval/report.md`（指标 + 逐题明细）、`eval/report.json`（前端评测页数据源，经 `GET /api/evaluation/report` 读取）和 `target/eval/details.json`（原始数据）。

> **状态说明**：以下结果为 P0–P3 新功能合入**之前**的离线评测（25 题、3 策略）；本轮未重跑评测，`eval/report.*` 仍为旧数据。多轮会话、缓存命中、Agent 未纳入评测；也**未实现** LLM-as-judge / RAGAS 等生成质量评测（见「已知限制与后续改进」）。

同一评测集、同一参数（每路候选 20，RRF k=60，top-k=5）对比三组策略：

| 策略 | Recall@5 | Recall@10 | MRR@10 |
|---|---|---|---|
| A 纯向量召回 | 1.000 | 1.000 | 0.925 |
| B 向量 + BM25（RRF） | 1.000 | 1.000 | 0.910 |
| C 向量 + BM25 + Rerank | 1.000 | 1.000 | 0.975 |

策略 C 端到端（Day 9 并行检索后重跑）：拒答正确率 25/25（100%），引用准确率 24/27（88.9%），答案带引用比例 20/20（100%），P95 延迟 12800ms，单次评测总耗时 222s。分阶段看检索已不是瓶颈：embed 150~280ms、两路召回并行 5~13ms，耗时主要在 LLM 生成（单题 `llmMs` ≈ 5~8s）。

结论与局限（如实记录）：

- 当前语料只有 6 篇、约 40 个切块，Recall@5 已饱和为 1.0，指标差异主要体现在排序质量（MRR）；
- Rerank 把 MRR@10 从 0.925 提升到 0.975（+5.4%），说明粗排噪声主要靠精排消除；
- 混合召回在此语料下 MRR（0.910）略低于纯向量（0.925）：语料太小，BM25 单字 + 相邻二元组的命中噪声被 RRF 放大，属于小规模评测的已知局限；语料扩大（几百份文档）后需要重新验证混合召回收益，不能把「混合召回一定更好」当结论。

### 引用质量排查（Day 7）

`eval/report.md` 末尾会列出「答案引用了 `[n]`，但该切片未命中标准关键词」的明细，用于定位引用错误：

- 第一次运行：4 处不匹配（Q2×2、Q8、Q17），引用准确率 27/32（84.4%）；
- 调整 `ChatService` 的 SYSTEM_PROMPT：增加「只引用与结论直接相关的编号；仅顺带出现关键词的片段不要引用、不要为凑数引用」；
- 第二次运行：不匹配降为 2 处（Q2×1、Q17×1），引用总数 33→27、引用准确率 84.4%→88.9%；
- Day 8 最终重跑：引用 23/25（92.0%），不匹配仍为 Q2、Q17 两处（与上述分析一致），P95 12587ms；
- Day 9 并行检索后重跑：引用 24/27（88.9%），不匹配 3 处（Q2×2：legacy-v0「5MB 上限」、competitor-note「20MB 上限」；Q17×1：evaluation.md「评测目标」），P95 12800ms；Q2 两处属于干扰文档的对抗性多引，Q17 仍是指标口径误伤；
- 残留 2 处分析：Q2 引用了干扰文档中的「文件上限 20MB」，属于**真实多引**（对抗性干扰样例有效）；Q17 引用的「评测目标」段落内容实际相关，按当前「文档名 + 标准关键词」判定属于**指标口径误伤**；
- 结论：单靠 prompt 不能完全消除引用错误，后续可增加「引用后校验 / 关键实体匹配」；当前口径与残留问题如实记录，不粉饰指标。

### 前端联调（Day 8）

前端位于仓库 `../frontend/`（Vue 3 + Vite）：开发时 `pnpm dev`（5173，代理 `/api` 到 8080）；演示时 `pnpm build`，后端托管 `../frontend/dist/`，浏览器打开 `http://localhost:8080/`，接口同源。前端已支持多轮会话（`conversationId` 存 `localStorage`、历史加载、「新会话」）、Agent 模式与 `steps` 展示、改写问题与缓存命中标记；详见 [`../frontend/README.md`](../frontend/README.md)。**前端暂无删除按钮**（删除仅有后端 API）。

评测页数据源为只读接口：

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/evaluation/report` | 读取 `eval/report.json`（评测测试生成），供前端评测页展示；未生成时 404 并提示生成命令 |

### 代码审查后的加固（Day 8 后）

按「先修正确性问题、再清坏味道」的原则做了一轮自查修复（见提交记录）：

- **限流器内存有上界**：每 64 次请求全量清扫过期 key；活跃 key 超过 1 万时按最近活跃时间淘汰，避免高基数 IP 长期运行吃内存；`keyCount()` 有单测覆盖；Redis 滑窗异常时回退到该内存实现；
- **SSE 线程模型收紧**：`chatExecutor` 改为 core8/max16/queue200 + `AbortPolicy`，队列满直接返回「请求过多」而不是占用 Tomcat 线程；客户端断开后通过 `SseEmitter` 回调置位 `clientGone`，停止消费 LLM 流（避免继续计费）；缓存回放/收尾（写缓存、写会话、摘要）都在 `done` 之后，不拖慢客户端；
- **N+1 与全表扫描**：文档列表的 chunk 数改为一次 `GROUP BY` 批量查询；`/summary` 改为数据库聚合；切块分页改为 Mapper 参数化 `LIMIT/OFFSET`；
- **Rerank 降级也拒答**：Rerank 未启用/失败时，用向量相似度 `< app.chat.min-vector-score` 兜底拒答，避免无关问题硬答；
- **检索并行 + 阶段耗时**：向量召回与 BM25 并行执行，日志输出 `embedMs/recallMs/fusionMs` 与 `retrieveMs/llmMs`，为 P95 拆解提供数据；
- **配置不写死个人工作空间**：yml 默认值改为公共 DashScope 端点，工作空间网关通过环境变量覆盖；`OSS_ENABLED`/`EMBEDDING_ENABLED` 与其他开关风格统一；
- **上传提前校验文件头**：pdf 校验 `%PDF-`、docx 校验 zip 头，改名的假文件直接 400，不再进解析器；
- **评测报告接口脱离工作目录**：文件不存在时回退到打包进 classpath 的 `eval/report.json`；
- **评测脚本清理**：删除死代码；`details.json` 记录每条引用是否被答案实际引用（`cited`）与是否命中标准关键词（`relatedByKeyword`），并输出不匹配明细。

### 已知限制与后续改进

- **评测**：仅 25 题离线检索评测（语料 6 篇 / 约 40 chunk，Recall@5 饱和），指标只能做策略横向对比，不能当能力证明；**未实现** LLM-as-judge / RAGAS 等生成质量评测；`eval/report.*` 尚未在 P0–P3 新功能后重跑（多轮/缓存/Agent 未纳入）。
- **缓存**：`app.cache.lock-ttl-ms` / `lock-wait-ms` 为预留配置，**未实现**分布式防击穿锁（缓存击穿时并发未命中可能重复调用 Embedding/Rerank/LLM）；版本 bump 后旧键不主动清理，依赖 TTL 自然过期；缓存命中不校验语料实时性（仅靠版本号失效）。
- **Agent**：不写会话记录（不落 `chat_message`，不参与多轮上下文/改写）、不做流式输出、不持久化步骤；拒答为三档规则（有引用 / 非检索工具成功 / 其余拒答）——因此无 `citations` 的响应可能是正常回答（计算/时间类问题，`refused=false`）也可能是拒答（`refused=true`），前端/调用方需以 `refused` 为准而非以 `citations` 是否为空为准；依赖模型支持 `tools` / `tool_calls`（`qwen3.7-flash` 以实测为准；若模型不支持 tools 返回 400，`AgentService` 捕获 LLM 异常后结束循环并按三档规则拒答（日志 warn，不透传 400），需在 `app.chat.model` 切换，当前无自动回退）；未做工具调用结果缓存；`/api/agent/chat` 按 `default` 组限流。
- **限流**：`X-Forwarded-For` 被直接信任（取首个 IP），生产必须置于可信代理后；Redis 异常回退内存时多实例计数会短暂不一致；未做用户级配额/全局限流。
- **删除**：仅后端 `DELETE /api/documents/{id}`，前端无删除按钮；删除与并发解析的竞态为尽力而为（异步任务失败只记日志，不写回已删文档）；没有「回收站/软删除」。
- **存储**：本地存储为单机目录，未做多副本/对象存储级持久性；OSS 仍支持但默认演示链路已切本地，OSS 冒烟默认跳过（需真实凭据）。
- **可观测性**：仅 TraceId + Micrometer/Prometheus + Actuator，未接入 APM/链路追踪后端；日志未做集中采集/告警；`/actuator/info` 未填充构建信息；未做 QPS/错误率告警规则。
- **Docker**：Dockerfile 与 Compose 的构建/启动方式已就绪；本机 Docker Hub 直连可能超时，可用镜像覆盖变量；**容器端到端验收以部署环境实测为准**（见 `docs/DEMO.md` 演示脚本 v2）。
- BM25 为应用层内存实现、每次查询重建索引，文档量大后应换 zhparser / Elasticsearch；
- 前端未用 vue-router（三视图 `v-if` 切换），因此无 SPA 深链刷新问题；后续若加路由需补 fallback；
- `token_count` 是估算值（CJK 字符 + 拉丁词），非模型真实 token；
- 引用准确率口径为「文档名一致 + 包含标准关键词」，存在指标口径误伤，当前如实记录；
- 评测报告页读取的是旧评测数据；多轮/缓存/Agent 暂无独立评测口径。

## 测试

```bash
mvn test
```

- **规模**：46 个测试类 / 346 个用例 / 0 失败 / 0 错误 / 3 跳过（跳过项：`EvaluationTest`（需 `-Deval.enabled=true`）与 `OssFileStorageSmokeTest`×2（需 `-Doss.smoke=true` 与真实 OSS 凭据）；Testcontainers 相关集成测试需本机 Docker，`@Testcontainers(disabledWithoutDocker=true)` 的类在无 Docker 时自动跳过；精确总数以 `VERIFICATION.md` 为准）。
- 单元测试使用 Mockito 模拟文件存储与业务依赖，不访问 OSS、不访问外网；
- 集成测试用 Testcontainers 启动 `pgvector/pgvector:pg17`（需本机 Docker），文件存储替换为内存实现或本地临时目录，Embedding 替换为桩实现（1024 维）；
- 集成测试覆盖完整管道：上传 → 异步解析 → 切块入库 → 向量化 → `EMBEDDED`；坏文件变 `FAILED`、向量化失败回退 `FAILED`、失败后可重试、`EMBEDDED` 文档重解析返回 409；以及路径穿越、空文件 400、不支持类型 415；
- DashScope Embedding 客户端用 JDK 内置 `HttpServer` 模拟接口，验证分批、顺序、重试与错误处理，不访问外网；LLM 客户端（同步/流式/工具调用）与 Rerank 客户端同样用 JDK `HttpServer` 模拟；
- 检索测试：分词器/BM25/RRF 单元测试；`@WebMvcTest` 验证检索接口契约；集成测试直插受控向量，验证「向量召回 + 关键词召回 + RRF 融合」的排序与降级（无关键词命中时仍返回向量候选），不依赖外网；
- 问答测试：ChatService 单测覆盖引用编号、prompt 拼装、两条拒答路径、多轮会话/改写回退、缓存命中与回放（含仍写会话）、SSE 线程池拒绝、客户端断开后停止消费模型流；`ChatIntegrationTest` 用真库 + 桩服务覆盖「检索 → Rerank → 引用 → 拒答 → SSE」整条链路；`ChatControllerTest` 校验同步/SSE 接口契约；
- 多轮会话测试：`ConversationServiceTest` 覆盖创建/复用/非法 id、历史拼接、达到阈值触发摘要并保留最近消息、摘要失败降级；`ConversationControllerTest` 校验 `GET /api/conversations/{id}` 与 404；`ConversationControllerDisabledTest` 校验关闭时接口不装配；
- 缓存测试：`QaCacheServiceTest` 覆盖键格式（含 `historyPrompt` 与 `topK`）、TTL（正常/拒答）、Redis 异常降级、版本 bump；`CacheConfigTest` 校验 `NoOp`/Redis 装配条件；`RedisInfraIntegrationTest` 验证 Redis 基础设施；
- 限流测试：内存滑窗与 Redis 滑窗单测（Lua ZSET 语义）、`RateLimitFilterTest`（分组、429、`Retry-After`、`X-Trace-Id`、指标）、`RateLimitIntegrationTest`、`RateLimitConfigTest`；`RedisEnabledStackIntegrationTest` 在真实 Redis 上验证第 3 次请求 429 且带 traceId；
- 可观测性测试：`TraceIdFilterTest`（复用合法头/非法头生成 32 位 hex/响应头/MDC 清理/429 也带）、`QaMetrics` 由问答/Agent/限流测试覆盖；
- Agent 测试：`AgentServiceTest` 27 个用例（工具循环、maxSteps 上限、未知工具/工具异常、引用去重全局编号、三档拒答：有引用正常回答 / 非检索工具成功无引用正常回答 / 未调工具或检索无引用或工具全失败时拒答、模型只给拒答文本时用引用兜底、LLM 首轮失败拒答、503 条件）、`AgentControllerTest`、`AgentControllerDisabledTest`、`KnowledgeSearchToolTest`（12 个用例，含相关性门槛：低 rerank 分 / 降级低或缺失向量分→空引用+note、降级高向量分保留引用）、`CalculatorToolTest`、`CurrentTimeToolTest`；
- 存储与删除测试：`LocalFileStorageTest`（key 格式、路径穿越、读写删、不存在 404）、`StorageConfigTest`、`OssFileStorageSmokeTest`（默认跳过）、`DocumentServiceTest`（删除语义、bump 版本）、`DocumentControllerTest`；`RedisEnabledStackIntegrationTest` 在真实 Redis + 本地存储下验证「删除 bump 缓存版本并移除本地文件」「上传写入本地目录」；
- 整栈测试：`RedisEnabledStackIntegrationTest` 用 Testcontainers 同时启动 pgvector + redis，开启 `REDIS_ENABLED`、`STORAGE_TYPE=local` 等，验证问答缓存命中、Redis 限流 429 与 traceId、删除 bump 版本与本地文件删除；
- 评测测试：`EvaluationTest` 默认跳过（会真实调用 DashScope，约 4~5 分钟），显式开启后自动生成 `eval/report.md`、`eval/report.json`，见「评测」一节；`EvaluationReportControllerTest` 用临时 `report.json` 验证读取与 404 提示；
- 真实 OSS 冒烟测试默认不执行，需显式开启（会真实上传/读取/删除一个临时对象）：

```bash
mvn test -Dtest=OssFileStorageSmokeTest -Doss.smoke=true
```

验证 AK 是否有效、bucket 是否可写、上传/下载/删除链路与 404 异常映射；执行结束自动删除冒烟对象。真实评测：

```bash
mvn test -Dtest=EvaluationTest -Deval.enabled=true
```

## 设计原则

1. 先跑通完整链路，再优化单点。
2. 每个检索策略都要有评测数据支撑，不凭感觉调参。
3. 回答必须有引用；检索不到时要明确说不知道。
4. 不虚构用户量、QPS 等无法验证的指标。
5. 缓存、限流、会话等增强能力都要有降级路径：Redis/模型/摘要失败不阻断问答主流程；降级行为写进文档与测试。
6. 未完成或未实测的内容如实标注（如未实现防击穿锁、未重跑评测、Agent 模型兼容性以实测为准）。
