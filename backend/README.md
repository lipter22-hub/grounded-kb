# 知源知识库（Grounded KB）

面向文档的检索增强问答平台：文档解析、混合检索、Rerank、引用溯源与效果评测。

> 目标不是“接一个大模型接口”，而是把文档进入知识库到回答有依据这条链路做完整，并能用指标证明检索质量。

> 仓库已拆分为 `backend/`（本目录）与 `frontend/` 同级；**以下所有命令均在本目录（`backend/`）下执行**。

## 技术栈

- Java 21 / Spring Boot 3.5.x / Maven
- PostgreSQL + pgvector（向量检索）
- 阿里云 OSS（对象存储，保存文档原件）
- 阿里云百炼 DashScope：
  - Embedding：`qwen3.7-text-embedding`（1024 维）
  - Rerank：`qwen3.7-text-rerank`（精排）
  - LLM：`qwen3.7-flash`（OpenAI 兼容接口，SSE 流式输出）
- BM25 关键词召回（应用层实现，CJK 单字 + 相邻二元组分词）
- Redis（缓存/限流，后续）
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
- [ ] Day 9：README/简历项目描述、面试防守
- [ ] Day 10：缓冲、演示、复盘

## 目录约定

```text
src/main/java/com/zhiyuan/kb/
├─ common/       # 通用响应、异常、配置
├─ config/       # 配置装配（OSS、Embedding 等）
├─ storage/      # 文件存储抽象与 OSS 实现
├─ document/     # 文档上传、解析、切块、向量化管道、元数据
├─ embedding/    # 向量化（DashScope 客户端）
├─ retrieval/    # 向量检索、BM25、融合、Rerank
├─ chat/         # 问答、引用、SSE
├─ evaluation/   # 评测报告只读接口（前端评测页）
└─ eval/         # 评测集与指标
```

## 本地启动

启动前先配置两类密钥（**都不要提交到 Git**）：

1. OSS：RAM 子账号，仅授予 `grounded-kb` bucket 的读写权限，不要用主账号 AK；
2. Embedding：阿里云百炼控制台创建的 DashScope API Key（`sk-` 开头）。

```bash
export ALIYUN_OSS_ACCESS_KEY_ID=...
export ALIYUN_OSS_ACCESS_KEY_SECRET=...
export DASHSCOPE_API_KEY=...
```

Windows 建议设为系统环境变量后**重启 IDEA/终端**使其生效。

```bash
docker compose up -d
mvn spring-boot:run
curl http://localhost:8080/health
```

预期返回：

```json
{"status":"UP","service":"grounded-kb"}
```

上传文档（支持 `pdf` / `docx` / `txt` / `md`，单文件不超过 20MB）：文件原件保存到阿里云 OSS 的 `documents/` 前缀下（key 为 UUID 文件名），数据库仅保存对象 key。

```bash
curl -F "file=@README.md" http://localhost:8080/api/documents
```

预期返回：

```json
{"code":200,"message":"success","data":{"id":1,"originalName":"README.md","status":"UPLOADED"}}
```

上传成功后异步执行「解析 → 切块 → 写入 `document_chunk` → 向量化写 `embedding`」，文档状态按
`UPLOADED → PARSING → CHUNKED → EMBEDDED` 流转；解析或向量化失败则变 `FAILED` 并写入 `error_message`，可手动重新触发。

### 文档接口

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/documents` | 上传文档（multipart，字段 `file`） |
| GET | `/api/documents` | 文档列表（含状态与 chunk 数） |
| GET | `/api/documents/{id}` | 文档详情 |
| GET | `/api/documents/{id}/chunks?page=1&size=50` | 分页查看切块（`size` 1~100） |
| POST | `/api/documents/{id}/parse` | 手动重新触发解析与向量化（仅 `UPLOADED`/`FAILED` 状态允许） |
| GET | `/api/documents/summary` | 各状态文档数量汇总（`byStatus`，前端状态卡片/排查用） |

```bash
curl -F "file=@README.md" http://localhost:8080/api/documents   # 上传，返回 id
curl http://localhost:8080/api/documents/1                       # 看状态与 chunk 数
curl "http://localhost:8080/api/documents/1/chunks?page=1&size=10"  # 看切块内容
```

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
| POST | `/api/chat` | 同步问答：检索 → Rerank → LLM，返回答案与引用列表 |
| POST | `/api/chat/stream` | SSE 流式问答：逐字输出 `token` 事件，最后 `done` 事件带完整答案与引用 |

```bash
# 同步：一次请求拿到完整答案与引用
curl -X POST http://localhost:8080/api/chat -H "Content-Type: application/json" \
  -d '{"question":"Recall@k 和 MRR 怎么计算","topK":5}'

# 流式：观察事件流
curl -N -X POST http://localhost:8080/api/chat/stream -H "Content-Type: application/json" \
  -d '{"question":"部署需要设置哪些环境变量"}'
```

- 请求字段：`question` 必填（≤500 字）；`topK` 默认 5（夹到 1~10）；
- 响应字段：`refused`（是否拒答）、`answer`、`citations[]`（`index` 即答案里的 `[n]` 编号，含 `documentName`/`chunkIndex`/`heading`/`content`）、`latencyMs`；
- 处理链路：向量 + BM25 召回各取 `retrieval-candidates` 条 → RRF 融合 → **Rerank 精排（`qwen3.7-text-rerank`）取 top-k** → 编号 `[1]..[n]` 拼进 prompt → LLM 只允许引用传入编号；
- **拒答两条路径**：① Rerank 最高分 < `app.chat.min-score`（默认 0.2）或没有候选 → 直接拒答、不调用 LLM；② 模型自己输出拒答文案 → `refused` 归为 true，避免「答了不知道却标记已回答」；
- SSE 事件协议：

| event | data（JSON） | 说明 |
|---|---|---|
| `meta` | `{"refused":false,"citations":[...]}` | 检索/Rerank 完成，前端可先渲染引用来源 |
| `token` | `{"delta":"回"}` | 答案逐字增量 |
| `done` | `{"answer":"完整答案","refused":false,"citations":[...],"latencyMs":7487}` | 结束事件 |
| `error` | `{"message":"..."}` | 生成失败（同样会置 `refused` 兜底） |

> 前端用 `fetch + ReadableStream` 读取即可（原生 `EventSource` 只支持 GET，本项目问答是 POST + JSON 请求体）。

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

### 可靠性（Day 7）

**限流**：`RateLimitFilter` 按「客户端 IP + 接口分组」做滑动窗口限流（默认 120 次/60 秒，问答组 20 次/60 秒，可配置）；超限返回 HTTP 429、`Retry-After: 60`，响应体仍是统一的 `ApiResponse`。当前为单机内存实现，多实例部署需换 Redis 计数（遗留项已记录）。

```yaml
app:
  rate-limit:
    enabled: ${RATE_LIMIT_ENABLED:true}
    window-seconds: ${RATE_LIMIT_WINDOW_SECONDS:60}
    default-limit: ${RATE_LIMIT_DEFAULT_LIMIT:120}   # /api/** 每分钟每 IP
    chat-limit: ${RATE_LIMIT_CHAT_LIMIT:20}          # /api/chat/** 单独更严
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

前端位于仓库 `../frontend/`（Vue 3 + Vite）：开发时 `pnpm dev`（5173，代理 `/api` 到 8080）；演示时 `pnpm build`，后端托管 `../frontend/dist/`，浏览器打开 `http://localhost:8080/`，接口同源。

评测页数据源为只读接口：

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/evaluation/report` | 读取 `eval/report.json`（评测测试生成），供前端评测页展示；未生成时 404 并提示生成命令 |

### 代码审查后的加固（Day 8 后）

按「先修正确性问题、再清坏味道」的原则做了一轮自查修复（见提交记录）：

- **限流器内存有上界**：每 64 次请求全量清扫过期 key；活跃 key 超过 1 万时按最近活跃时间淘汰，避免高基数 IP 长期运行吃内存；`keyCount()` 有单测覆盖；
- **SSE 线程模型收紧**：`chatExecutor` 改为 core8/max16/queue200 + `AbortPolicy`，队列满直接返回「请求过多」而不是占用 Tomcat 线程；客户端断开后通过 `SseEmitter` 回调置位 `clientGone`，停止消费 LLM 流（避免继续计费）；
- **N+1 与全表扫描**：文档列表的 chunk 数改为一次 `GROUP BY` 批量查询；`/summary` 改为数据库聚合；切块分页改为 Mapper 参数化 `LIMIT/OFFSET`；
- **Rerank 降级也拒答**：Rerank 未启用/失败时，用向量相似度 `< app.chat.min-vector-score` 兜底拒答，避免无关问题硬答；
- **检索并行 + 阶段耗时**：向量召回与 BM25 并行执行，日志输出 `embedMs/recallMs/fusionMs` 与 `retrieveMs/llmMs`，为 P95 拆解提供数据；
- **配置不写死个人工作空间**：yml 默认值改为公共 DashScope 端点，工作空间网关通过环境变量覆盖；`OSS_ENABLED`/`EMBEDDING_ENABLED` 与其他开关风格统一；
- **上传提前校验文件头**：pdf 校验 `%PDF-`、docx 校验 zip 头，改名的假文件直接 400，不再进解析器；
- **评测报告接口脱离工作目录**：文件不存在时回退到打包进 classpath 的 `eval/report.json`；
- **评测脚本清理**：删除死代码；`details.json` 记录每条引用是否被答案实际引用（`cited`）与是否命中标准关键词（`relatedByKeyword`），并输出不匹配明细。

### 已知限制与后续改进

- 评测语料仅 6 篇 / 约 40 chunk，Recall@5 饱和，指标只能做策略横向对比，不能当能力证明（详见上文「结论与局限」）；
- BM25 为应用层内存实现、每次查询重建索引，文档量大后应换 zhparser / Elasticsearch；
- 限流为单机内存版，多实例部署需换 Redis；未做全局限流与用户级配额；
- 前端未用 vue-router（三视图 `v-if` 切换），因此无 SPA 深链刷新问题；后续若加路由需补 fallback；
- `token_count` 是估算值（CJK 字符 + 拉丁词），非模型真实 token；
- 多轮会话未实现（V4 已删除未使用的 `qa_session` 预留表）；
- 未提供 Dockerfile / CI / OpenAPI(Swagger)；监控仅演示级（Actuator 已关闭 `show-details`）；
- 引用准确率口径为「文档名一致 + 包含标准关键词」，存在指标口径误伤，当前如实记录。

## 测试

```bash
mvn test
```

- 单元测试使用 Mockito 模拟文件存储与业务依赖，不访问 OSS、不访问外网；
- 集成测试用 Testcontainers 启动 `pgvector/pgvector:pg17`（需本机 Docker），文件存储替换为内存实现，Embedding 替换为桩实现（1024 维），无 Docker 时整类自动跳过；
- 集成测试覆盖完整管道：上传 → 异步解析 → 切块入库 → 向量化 → `EMBEDDED`；坏文件变 `FAILED`、向量化失败回退 `FAILED`、失败后可重试、`EMBEDDED` 文档重解析返回 409；以及路径穿越、空文件 400、不支持类型 415；
- DashScope Embedding 客户端用 JDK 内置 `HttpServer` 模拟接口，验证分批、顺序、重试与错误处理，不访问外网；
- 检索测试：分词器/BM25/RRF 单元测试；`@WebMvcTest` 验证检索接口契约；集成测试直插受控向量，验证「向量召回 + 关键词召回 + RRF 融合」的排序与降级（无关键词命中时仍返回向量候选），不依赖外网；
- 问答测试：Rerank/LLM 客户端用 JDK 内置 `HttpServer` 模拟；ChatService 单测覆盖引用编号、prompt 拼装、两条拒答路径，以及 SSE 线程池拒绝、客户端断开后停止消费模型流；`ChatIntegrationTest` 用真库 + 桩服务覆盖「检索 → Rerank → 引用 → 拒答 → SSE」整条链路；
- 可靠性测试：限流器滑动窗口单测、限流 Filter 单测、全局异常处理单测；Testcontainers 集成验证真实 429（含 `Retry-After`）与「启动恢复 PARSING 文档」；
- 评测报告接口测试：`@WebMvcTest` 用临时 `report.json` 验证读取与 404 提示；
- 评测测试：`EvaluationTest` 默认跳过（会真实调用 DashScope，约 4~5 分钟），显式开启后自动生成 `eval/report.md`、`eval/report.json`，见「评测」一节；
- 共 133 个测试（130 通过 + 3 个默认跳过：2 个 OSS 冒烟 + 1 个评测）；
- 真实 OSS 冒烟测试默认不执行，需显式开启（会真实上传/读取/删除一个临时对象）：

```bash
mvn test -Dtest=OssFileStorageSmokeTest -Doss.smoke=true
```

验证 AK 是否有效、bucket 是否可写、上传/下载/删除链路与 404 异常映射；执行结束自动删除冒烟对象。

## 设计原则

1. 先跑通完整链路，再优化单点。
2. 每个检索策略都要有评测数据支撑，不凭感觉调参。
3. 回答必须有引用；检索不到时要明确说不知道。
4. 不虚构用户量、QPS 等无法验证的指标。
