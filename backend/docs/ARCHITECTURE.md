# 系统架构与关键设计

> 配套阅读：[README](../README.md)（启动与接口）、[DEMO](DEMO.md)（5 分钟演示脚本 + 演示脚本 v2）、[INTERVIEW](INTERVIEW.md)（面试问答）、[RESUME](RESUME.md)（简历描述）。
> 本文数字均来自代码/测试/旧评测报告：后端 `mvn test` 全量 **46 个测试类 / 346 用例 / 0 失败 / 0 错误 / 3 跳过**（Agent 拒答规则更新后新增用例，精确总数以 `VERIFICATION.md` 为准）；评测为 25 题 / 6 篇文档 / 约 40 个切块（**P0–P3 之前**的旧结果，尚未重跑）。Docker 容器端到端验收由部署环境实测，本文只描述构建/启动方式与代码级/集成测试级事实。

## 1. 总体架构

```mermaid
flowchart LR
    FE["浏览器<br/>Vue 3 + Vite<br/>文档管理 / 知识问答 / 评测报告"]
    TF["TraceIdFilter<br/>X-Trace-Id + MDC"]
    RL["RateLimitFilter<br/>IP + 分组滑窗<br/>Redis Lua ZSET / 内存回退"]
    FC["Controller 层<br/>Document / Retrieval / Chat / Conversation / Agent / Evaluation"]
    SV["Service 编排<br/>上传 · 处理管道 · 会话 · 缓存 · 改写 · 检索 · 问答 · Agent"]
    EX["线程池<br/>documentExecutor / chatExecutor / retrievalExecutor"]
    DB[("PostgreSQL 17 + pgvector<br/>document · document_chunk<br/>conversation · chat_message")]
    RD[("Redis 7<br/>kb:answer:* · kb:cache:version<br/>kb:ratelimit:*")]
    ST[("存储<br/>本地 /app/data/documents<br/>或 阿里云 OSS")]
    DS["DashScope<br/>Embedding / Rerank / LLM<br/>(tools / tool_calls)"]
    OBS["可观测性<br/>Micrometer → /actuator/prometheus<br/>Actuator health/metrics"]
    FE -->|"HTTP / SSE"| TF --> RL --> FC --> SV
    SV --> EX
    SV --> DB
    SV --> RD
    SV --> ST
    SV --> DS
    SV --> OBS
```

- 单体服务，单机/单容器部署：Vue 3 构建产物 `dist/` 由 Spring Boot 直接托管（本地 `../frontend/dist/`，镜像内 `/app/frontend/dist/`），接口同源；
- 外部依赖四样：PostgreSQL（pgvector 扩展）、Redis（可选：答案缓存 + 分布式限流）、DashScope 模型网关、对象存储（本地磁盘或阿里云 OSS）；Redis 不可用时自动降级，不阻断问答；
- 读请求走 HTTP；问答有同步 `POST /api/chat` 与流式 `POST /api/chat/stream`（SSE）两种形态；Agent 仅同步 `POST /api/agent/chat`；
- 请求进入后先由 `TraceIdFilter`（最高优先级）确定 traceId，再经过 `RateLimitFilter`（`HIGHEST_PRECEDENCE+10`），因此 429 响应同样带 `X-Trace-Id` 并计入指标。

## 2. 上传 → 可检索（异步处理管道）

```mermaid
sequenceDiagram
    participant U as 用户
    participant API as DocumentController
    participant S as DocumentService
    participant ST as 存储(Local/OSS)
    participant Q as documentExecutor
    participant P as DocumentProcessingService
    participant DB as PostgreSQL
    participant E as DashScope
    participant RD as Redis(缓存版本)
    U->>API: POST /api/documents (multipart)
    API->>S: upload(file)
    S->>S: 校验大小 / 扩展名 / 文件头 / 文件名清洗
    S->>ST: store() → 返回 storage_key
    S->>DB: insert document(status=UPLOADED)
    S->>Q: parseAsync(id)
    S-->>API: 200（UPLOADED）
    Q->>P: process(id)
    P->>DB: CAS：UPLOADED/FAILED → PARSING
    P->>ST: open(storage_key) → 字节流
    P->>P: 解析（PDF/Word/文本）→ ParsedBlock
    P->>P: 切块（500 字 / 重叠 50 / 句末回退）→ Chunk
    P->>DB: 事务：删旧 chunk → 插 chunk → CHUNKED
    P->>E: embedding（10 条/批，失败退避重试）
    P->>DB: 事务：写 embedding → EMBEDDED
    P->>RD: INCR kb:cache:version（成功/失败路径都 bump）
    Note over P,DB: 任一步失败 → FAILED + error_message，可手动重试；版本 bump 使旧答案缓存失效
```

关键点：

1. HTTP 只做「收件 + 登记 + 派活」，解析/向量化全部异步，前端轮询状态；
2. 进入处理前用 CAS 抢占（`WHERE status IN ('UPLOADED','FAILED')`），并发触发不会重复处理；
3. 写 chunk 与改状态在同一事务；失败状态用独立事务落库，避免永远卡在 PARSING；
4. 服务重启时，`StaleDocumentRecovery` 把 UPLOADED/PARSING/CHUNKED 置 FAILED 并写明原因，之后可手动重试；
5. 存储抽象 `StorageService`：`LocalFileStorage`（`app.storage.type=local`）写 `yyyy/MM/dd/<uuid>.<ext>` 并防路径穿越；`OssFileStorage`（`app.storage.type=oss`）写 OSS `documents/` 前缀；两者语义对齐（store/open/delete）；
6. 解析/向量化/重解析/删除成功或失败都会 `bumpVersion`（`INCR kb:cache:version`），Redis 异常只记 warn。

## 3. 问答链路（会话 → 缓存 → 改写 → 混合召回 → Rerank → 引用 → 流式生成）

```mermaid
sequenceDiagram
    participant U as 用户
    participant C as ChatController
    participant CS as ChatService
    participant CV as ConversationService
    participant CA as AnswerCache(Redis/NoOp)
    participant R as RetrievalService
    participant DB as PostgreSQL(pgvector)
    participant K as BM25(内存索引)
    participant E as Embedding
    participant RR as Rerank
    participant L as qwen3.7-flash
    U->>C: POST /api/chat 或 /api/chat/stream
    C->>CS: ask/stream(question, topK, conversationId)
    CS->>CV: getOrCreate + loadHistory → historyPrompt
    CS->>CA: get(原问题, historyPrompt, topK)
    alt 命中缓存
        CA-->>CS: CachedAnswer(refused, answer, citations)
        CS-->>U: meta(cached=true) → token(整段) → done(cached=true)
        CS->>CV: append(..., cached=true) + maybeSummarize（done 之后）
    else 未命中
        CS->>L: Query Rewrite（有历史且开启改写，失败回退原问题）
        CS->>E: embed(effectiveQuestion)
        par 两路并行召回
            CS->>DB: 向量余弦 top 20
        and
            CS->>K: BM25 top 20（CJK 单字 + 相邻二元组）
        end
        CS->>CS: RRF 融合（k=60）
        CS->>RR: Rerank 取 top-k=5
        CS->>CS: 拒答判定（Rerank 分 < min-score；降级时用向量分 < min-vector-score）
        CS-->>U: meta(refused, citations, conversationId, rewrittenQuery, cached=false)
        CS->>L: prompt =【资料】[n] +【历史对话】+【问题】
        L-->>CS: 流式 token
        CS-->>U: token 事件（检测到 clientGone 立即停止消费）
        CS-->>U: done 事件（answer + refused + citations + latencyMs + ...）
        CS->>CA: put(原问题, historyPrompt, topK, answer)（done 之后；拒答也缓存）
        CS->>CV: append + maybeSummarize（done 之后）
    end
```

关键点：

1. **会话准备**：`app.conversation.enabled=true`（默认）时，请求未带/非法/不存在的 `conversationId` 都由 `getOrCreate` 新建并返回真实 id；只有会话关闭才退化为单轮。会话读写失败降级为单轮继续回答（不阻断主流程）；
2. **缓存查询在检索与改写之前**：键 = 用户原问题 + `historyPrompt` + `topK`；命中后不调 Embedding / Rerank / LLM，也不触发改写（`rewrittenQuery=null`），但照常写会话消息（`cached=true`）并可能触发摘要；同步与 SSE 语义一致；
3. 引用编号 `[n]` 与 Rerank 后的 chunk 一一绑定，prompt 里只给这些编号，前端点击可看原文；
4. 拒答两条路径：阈值直接拒答（不调用 LLM）、模型输出拒答文案后统一标记 `refused=true`；拒答也写缓存（短 TTL）并写会话；
5. SSE 由固定池（core8/max16/queue200，`AbortPolicy`）执行，队列满立即回 `error` 事件；客户端断开置 `clientGone`，停止消费模型流避免继续计费；写缓存、写会话（含摘要）放到 `done` 之后再执行，不拖慢客户端收尾；
6. 检索阶段已并行化，旧评测实测 embed 150~280ms、两路召回 5~13ms，端到端耗时主要在 LLM 生成（单题 `llmMs` ≈ 5~8s）。

## 4. 多轮会话与摘要（P1）

**表结构**（`V5__conversation.sql`）：

```text
conversation(id BIGSERIAL PK, summary TEXT, summarized_until BIGINT, created_at, updated_at)
chat_message(id BIGSERIAL PK, conversation_id BIGINT FK → conversation(id) ON DELETE CASCADE,
             role VARCHAR(16) [user|assistant], content TEXT, citations JSONB,
             refused BOOLEAN, cached BOOLEAN, rewritten_query TEXT, created_at)
             INDEX idx_chat_message_conversation(conversation_id)
```

**消息流**：

1. 每次问答（含缓存命中）追加两条消息：`user`（用户原问题）与 `assistant`（答案、`citations`、`refused`、`cached`、`rewritten_query`）；
2. `loadHistory` 将 `conversation.summary`（较早对话的摘要）与最近 `max-history-messages` 条消息（默认 6，夹到 1~50）拼成 `historyPrompt`；`summary` 为空时只拼最近消息；`historyPrompt` 同时用于：拼进问答 prompt 的「【历史对话】」、Query Rewrite 的输入、缓存键哈希；
3. `GET /api/conversations/{id}` 返回 `ConversationDetail(conversationId, summary, messages[])`；`messages[]` 为 `MessageView(role, content, citations, createdAt, refused, cached, rewrittenQuery)`（`NON_NULL` 序列化）。

**摘要触发（`maybeSummarize`）**：

- 读取 `summarized_until` 之后尚未摘要的消息（pending），当 pending 数 ≥ `summary-threshold`（默认 8）时触发；
- 把「已有摘要 + 较早的 pending 消息」合并，保留最近 `summary-keep`（默认 4）条消息不摘要；输入拼接后截断到 8000 字符；
- 调用 LLM（`SUMMARY_SYSTEM_PROMPT`：保留问题意图/关键事实/结论/文档名/未解决问题、不编造、只输出正文、300 字以内），成功后更新 `conversation.summary` 并把 `summarized_until` 推进到最后一条被摘要的消息 id；
- 摘要失败只记 warn，不阻断问答；`app.chat.enabled=false` 时跳过摘要（`LlmClient` 缺失），历史读写照常；
- 摘要是在消息追加后触发的，且 SSE 场景放在 `done` 之后执行，不增加客户端等待时间。

**配置**（`app.conversation.*`）：`enabled`（默认 true）、`max-history-messages`（6）、`summary-threshold`（8）、`summary-keep`（4）、`rewrite-enabled`（true）。

**设计取舍**：

- 只保留「摘要 + 最近若干条原文」，而非把全部历史塞进 prompt：控制 token 与延迟，同时保留近期上下文细节；
- 摘要触发按消息条数（8 条 ≈ 4 轮）而非按 token 精确计数：实现简单、可预测，够用即可；需要更精细时再改为 token 预算；
- `conversationId` 在问答响应/SSE 中以字符串返回（`conversationId` 为 BIGSERIAL，避免 JS 大整数精度丢失），会话详情接口中为数字。

## 5. Query Rewrite（P1）

**触发条件**（三者同时满足）：

1. `scope.conversationId() != null`（会话功能开启且已落到会话）；
2. `historyPrompt` 非空（确实有历史/摘要）；
3. `conversationService.isRewriteEnabled()`（`app.conversation.enabled && app.conversation.rewrite-enabled`）。

**流程**：调用 `LlmClient.complete(REWRITE_SYSTEM_PROMPT, buildRewriteUserPrompt(question, historyPrompt))`，把历史对话与当前追问交给 LLM，输出独立、可检索的问题。

**回退规则**：LLM 异常、返回空、或结果与原文相同 → 回退原问题，`rewrittenQuery=null`，不报错（记日志）；只有非空且与原文不同才采用改写结果，并写入 `rewrittenQuery`（同时写入 assistant 会话消息的 `rewritten_query` 列）。

**边界**：

- 改写只影响检索与生成用的 `effectiveQuestion`；缓存键仍用**用户原问题 + historyPrompt + topK**（缓存在改写之前查询，命中时不需要改写）；
- 写入会话的 user 消息仍是用户原问题；`meta`/`done` 里的 `rewrittenQuery` 供前端展示；
- 仅会话模式可用；单轮问答（会话关闭）不触发改写；
- 改写的额外成本：每次多轮未命中缓存的请求多一次 LLM 调用；失败不阻断主流程。

## 6. 答案缓存（Redis，P1）

| 设计项 | 方案 | 理由 / 代价 |
|---|---|---|
| 键 | `kb:answer:{version}:{sha256hex(question + "\n" + historyPrompt + "\n" + topK)}` | 键长固定（哈希）、不泄露问题原文；含 `historyPrompt` 避免跨会话/跨上下文串答；含 `topK` 避免不同召回条数复用同一答案；版本前缀让语料变更后一键失效 |
| 版本 | `kb:cache:version`（INCR；初始按 `0`） | 不需要扫描/删除旧键；旧键靠 TTL 过期 |
| 版本 bump | 文档解析/向量化/重解析/删除成功或失败都 `INCR` | 语料/知识库变化后，旧答案不再命中；bump 失败只记 warn |
| TTL | 答案 `app.cache.ttl-seconds`=3600s；拒答 `app.cache.negative-ttl-seconds`=60s | 正常答案可复用较久；拒答短 TTL 防止长时间「记住不知道」，也避免重复打模型/检索 |
| 命中行为 | 不检索、不调 Embedding/Rerank/LLM；回放 `answer`/`refused`/`citations`；`cached=true`；仍写会话消息 | 显著降低重复问题的延迟与成本；会话历史连续；写会话失败不影响响应 |
| 降级 | `get` 异常 → warn + 按未命中；`put`/`bumpVersion` 异常 → warn 吞掉；默认 `NoOpAnswerCache` 完全不访问 Redis | Redis 挂了只损失缓存收益，聊天/删除/上传不失败；`app.redis.enabled=false` 时无需部署 Redis |
| 防击穿 | **未实现**。`app.cache.lock-ttl-ms`（5000）与 `lock-wait-ms`（800）仅预留 | 同一时刻多个相同问题未命中会并发调用模型（击穿）；后续可用 SETNX 互斥 + 等待/重查实现 |

**为什么不缓存「问题 + 改写后的问题」为键**：缓存查询发生在改写之前（省一次 LLM 调用），若键包含改写结果就不得不先改写；而原问题 + `historyPrompt` 已足以区分上下文语义。代价是：同一原问题在相同历史下若改写结果变化，会直接命中旧答案——这与「答案由问题+上下文+topK 决定」的假设一致，可接受。

**缓存命中与指标**：`kb.qa.cache{result=hit|miss}`、`kb.qa.requests{mode,refused,cached}`；命中缓存仍计入 `kb.qa.requests{cached=true}` 与 `kb.qa.latency`。

## 7. 轻量 Agent（P3）

**定位**：非核心问答路径的「可选增强」——用于需要「检索 + 计算/时间」组合工具的场景；核心问答链路（`/api/chat`）保持稳定、可评测、可降级。

```mermaid
sequenceDiagram
    participant U as 用户
    participant AC as AgentController
    participant AS as AgentService
    participant L as LLM(tools)
    participant T as 工具集合
    participant R as Retrieval + Rerank
    participant M as QaMetrics
    U->>AC: POST /api/agent/chat {question, topK}
    AC->>AS: run(question, topK)
    loop 最多 maxSteps=4 轮
        AS->>L: completeWithTools(system, messages, tools)
        alt 返回 tool_calls
            AS->>T: 执行 knowledge_search / calculator / current_time
            T-->>AS: 结果（knowledge_search → citations JSON）
            AS->>AS: 引用按 chunkId 去重、全局重编号 1..n
            AS->>L: 回填 tool 消息（截断到 tool-output-max-chars）
        else 返回最终文本或无工具调用
            AS->>AS: 记录 finalContent 并结束循环
        end
    end
    AS->>AS: 三档拒答判定（有引用 / 非检索工具成功 / 其余拒答）+ 补引用标记或兜底答案
    AS->>M: recordChat("agent", refused, false, latencyMs) + recordAgentSteps(n)
    AS-->>AC: AgentResponse(answer, refused, citations, steps, latencyMs)
    AC-->>U: 统一 ApiResponse 包装
```

**工具**：

| 工具 | 参数 | 行为 |
|---|---|---|
| `knowledge_search` | `query`（必填）、`topK`（可选，默认 5，夹 1~10） | 复用混合检索 + Rerank + 引用构建；`candidates` 取 `app.chat.retrieval-candidates`，融合条数 `min(50, max(topK, candidates))`；返回 `{query,total,citations:[{index,chunkId,documentId,documentName,chunkIndex,heading,content}],summary}`；相关性门槛与 `ChatService.shouldRefuse` 一致（Rerank 生效看 `app.chat.min-score`，降级看 `app.chat.min-vector-score`），不达标→空 citations + `note`，避免弱相关片段被当引用（知识库外问题落档③拒答） |
| `calculator` | `expression`（必填，≤200 字符） | 递归下降解析，仅接受数字、小数点、`+ - * /`、括号与空白；除 0/NaN/Infinity 报错；整数结果不带小数点、小数不用科学计数法、`-0` 归 0 |
| `current_time` | 无参数 | 返回 `Asia/Shanghai` 时区 `yyyy-MM-dd HH:mm:ss` |

**引用与防幻觉**：

1. 只有 `knowledge_search` 成功返回的引用才进入全局 `citations`；工具失败（`错误：...`）不计入；
2. 按 `chunkId` 去重、按首次出现顺序全局重编号 `1..n`（多轮检索、重复 chunk 只保留一次、编号不跳号），并把改写后的 `citations` / `summary` 回传给模型，要求其按新编号 `[n]` 引用；
3. 最终答案若没有 `[n]` 标记，自动追加「引用来源：[n] 文档名；…」；若最终文本为空/只含拒答文案但已有引用，则用检索片段拼兜底答案（每段截断 160 字）。

**拒答判定（三档，以 `AgentService` 当前代码为准）**：

| 档位 | 条件 | 结果 |
|---|---|---|
| ① 有知识库引用 | 过程收集到 `knowledge_search` 返回的 `citations` 非空 | `refused=false`；answer 优先用模型最后一次有效最终文本（缺 `[n]` 自动补「引用来源」）；模型只给拒答/空文本或 `maxSteps` 未收敛时用引用片段摘要兜底 |
| ② 非检索工具成功 | 无 `citations`，但 `calculator` / `current_time` 等非检索工具**成功执行**（输出不以 `错误：` 开头），且模型给出了有效最终文本 | `refused=false`；answer=模型最终文本，`citations=[]`（计算/时间类问题不需要知识库依据） |
| ③ 其余情况 | 未调用任何工具直接作答、`knowledge_search` 未返回任何引用、工具全部失败/参数非法、模型只给拒答文本或空文本、LLM 首轮失败 | `refused=true`；answer 固定为「知识库中未找到相关内容。」 |

> 注意：**「无引用」不等于必然拒答**——档 ② 允许非检索工具成功时正常回答（`citations=[]`）；反过来，模型只给拒答文本时即使有引用也走兜底摘要而非原样输出拒答。

**防死循环与约束**：

- 循环硬上限 `max-steps`（默认 4，配置 ≤0 回落 4、超过 20 夹到 20）；达到上限即停，按三档规则收尾（已有引用则兜底摘要，非检索工具成功且有最终文本则正常返回，否则拒答）；
- 模型返回空内容/无 `tool_calls` → 结束循环；LLM 异常 → warn + 提前结束，按三档规则收尾；
- 未知工具、工具异常、参数非法 → 转成 `错误：...` 文本回传模型（不中断循环）；`knowledge_search` 未给 `topK` 时注入当前请求的 `limit`；
- 写入 `steps` 的 `output` 截断到 `tool-output-max-chars`（默认 300，超出加 `…`），控制响应体与前端展示压力；
- **不写会话记录**（不落 `chat_message`、不参与多轮历史与改写）、**不做流式**、**不持久化步骤**；`app.agent.enabled=false` 时接口 404；`app.chat.enabled=false` 时返回 503；
- 模型兼容性：通过 DashScope OpenAI 兼容 `/chat/completions` 的 `tools`/`tool_calls` 调用；需使用支持工具调用的模型（如 `qwen3.7-flash`，**以实测为准**）；模型不支持 `tools` 返回 400 时，`AgentService` 捕获 LLM 异常后结束循环并按三档规则拒答（`steps` 可能为空，日志 warn），不会把 400 透传给调用方；需切 `app.chat.model`（`CHAT_MODEL`），当前无自动回退。

**限流**：`/api/agent/chat` 不以 `/api/chat` 开头，按 `default` 组（默认 120 次/60 秒/IP）计数，而非 `chat` 组（20 次/60 秒）。

## 8. 可观测性（P2）

### 8.1 TraceId 传播

```text
客户端请求（可带 X-Trace-Id）
  → TraceIdFilter（@Order(HIGHEST_PRECEDENCE)）
      合法（^[A-Za-z0-9._-]{1,64}$）→ 复用；否则 UUID 去 '-' 生成 32 位 hex
      → MDC.put("traceId", id) + response.setHeader("X-Trace-Id", id)
  → RateLimitFilter（HIGHEST_PRECEDENCE+10）：429 响应也会带 X-Trace-Id（trace 已写入）
  → Controller / Service / 线程池任务（同请求线程内 MDC 有效；SSE 异步线程的日志另带业务字段）
  → finally：MDC.remove("traceId")
```

- 日志格式：`logging.pattern.level: "%5p [%X{traceId:-}]"`，每行日志前缀带 traceId（无 trace 时为空）；限流 warn 日志含 `ip/path/group/limit`，问答完成日志含 `question/rewrittenQuery/conversationId/refused/citations/retrieveMs/llmMs/latencyMs`；
- 响应头 `X-Trace-Id` 便于前端/调用方把一次请求的日志串起来；429 也可通过该头定位限流日志。

### 8.2 Micrometer 指标

| 指标 | 类型 | 标签 | 触发点 |
|---|---|---|---|
| `kb.qa.requests` | Counter | `mode`（sync/stream/agent）、`refused`（true/false）、`cached`（true/false） | 同步问答、SSE 问答、Agent 完成时 |
| `kb.qa.latency` | Timer | `mode` | 同上（毫秒，`latencyMs>=0` 时记录） |
| `kb.qa.cache` | Counter | `result`（hit/miss） | 每次问答缓存查询（未启用 Redis 时恒为 miss） |
| `kb.agent.steps` | Summary | — | 每次 Agent 请求结束（记录实际执行的工具步数，`max(steps,0)`） |
| `kb.rate_limit.rejected` | Counter | `group`（chat/default） | 限流拒绝时（`null` 归为 default） |

- 暴露端点：`management.endpoints.web.exposure.include: health,info,metrics,prometheus`；`micrometer-registry-prometheus` 提供 `/actuator/prometheus`；`management.endpoint.health.show-details` 关闭（不暴露数据源/磁盘细节）；业务健康检查 `GET /health` 供容器 `HEALTHCHECK` 使用；
- 指标名/标签与 `QaMetrics` 代码一一对应；新增指标时同步更新本文档与 README。

## 9. 限流与本地存储设计

### 9.1 限流：Redis 滑窗 + 内存回退

- `RateLimitFilter`（`@Order(HIGHEST_PRECEDENCE+10)`，仅拦 `/api/**`，`app.rate-limit.enabled=false` 时跳过）：`/api/chat` 前缀 → `chat` 组（`chat-limit`，默认 20/60s）；其余 `/api/**` → `default` 组（`default-limit`，默认 120/60s）；注意 `/api/agent/chat` 归 `default` 组；
- IP 取 `X-Forwarded-For` 首个地址（逗号前 trim），否则 `getRemoteAddr()`；**直接信任该头**，仅适用于演示/可信代理之后；
- `RateLimiter` 接口：`tryAcquireWithRetryAfter(key, limit, window)`，返回是否放行与 `retryAfterSeconds`；
- `RedisSlidingWindowRateLimiter`（`app.rate-limit.redis-enabled=true`，默认继承 `app.redis.enabled`）：Lua 脚本操作 ZSET（`ZREMRANGEBYSCORE` 清理窗口外 + `ZCARD` 计数 + `ZADD` 记录本次 + `PEXPIRE`），键 `kb:ratelimit:{group}:{clientIp}`；需要多实例共享计数时启用；Redis 异常 → warn 并回退内存 `SlidingWindowRateLimiter`；
- 内存 `SlidingWindowRateLimiter`（`redis-enabled=false` 或回退时）：单机计数；每 64 次请求清扫过期 key，活跃 key 超过 1 万按最近活跃时间淘汰，避免高基数 IP 吃内存；`keyCount()` 有单测；
- 被拒：429 + `Retry-After`（`retryAfter>0` 用它，否则 window 秒数且至少 1）+ 统一 JSON `{"code":429,"message":"请求过于频繁，请稍后再试","data":null}` + `X-Trace-Id`，`kb.rate_limit.rejected{group}` 计数。

### 9.2 本地存储与 OSS 切换

- `StorageService` 抽象（`store/open/delete`），`LocalFileStorage` 与 `OssFileStorage` 按 `app.storage.type`（`local`/`oss`）与 `app.oss.enabled` 装配；生产默认 `oss`，Docker 镜像/Compose 默认 `local`；
- 本地 key：`yyyy/MM/dd/<uuid>.<小写扩展名>`（扩展名白名单 `^[a-z0-9]{1,16}$`，非法时省略扩展名）；根目录 `app.storage.local-path` 规范化为绝对路径；
- 安全：`requireSafeKey` 拒绝空、`\0`、绝对路径/盘符、`..`、规范化后越出根目录的 key → 400 `非法的文件路径`；`open` 不存在 → 404 `文件不存在: {key}`；`delete` 不存在视为成功，失败只 warn；
- 一致性：上传时先 `store` 再插库，插库失败清理文件（与 OSS 一致）；删除时先删 DB 行再静默删文件；bump 缓存版本在文档处理/删除成功后执行。

## 10. 部署拓扑（P0）

```mermaid
flowchart LR
    B["浏览器"] -->|"http://localhost:${APP_PORT:-8080}"| APP["app 容器<br/>grounded-kb-app<br/>eclipse-temurin:21-jre-alpine<br/>非 root 用户 app<br/>java -XX:MaxRAMPercentage=75.0 -jar /app/app.jar"]
    APP -->|"jdbc:postgresql://postgres:5432/grounded_kb"| PG["postgres 容器<br/>pgvector/pgvector:pg17<br/>5432:5432<br/>卷 grounded_pgdata"]
    APP -->|"redis:6379"| RD["redis 容器<br/>redis:7-alpine（AOF）<br/>6379:6379<br/>卷 grounded_redisdata"]
    APP -->|"挂载 /app/data"| VOL["卷 grounded_data<br/>/app/data/documents 上传原件"]
    APP -->|"HTTPS"| DS["DashScope<br/>Embedding / Rerank / LLM"]
```

- Compose（`backend/docker-compose.yml`，`name: grounded-kb`）：`postgres`（健康检查 `pg_isready -U grounded -d grounded_kb`）、`redis`（`redis-cli ping`）、`app`（`depends_on` 两者 `condition: service_healthy`；`${APP_PORT:-8080}:8080`；`restart: unless-stopped`）；
- `app` 关键环境变量：`DB_URL=jdbc:postgresql://postgres:5432/grounded_kb`、`DB_USER/DB_PASSWORD=grounded`、`SPRING_DATA_REDIS_HOST=redis`、`SPRING_DATA_REDIS_PORT=6379`、`REDIS_ENABLED=true`、`STORAGE_TYPE=local`、`STORAGE_LOCAL_PATH=/app/data/documents`、`OSS_ENABLED=false`、`SPRING_WEB_RESOURCES_STATIC_LOCATIONS=file:/app/frontend/dist/,classpath:/static/`、`DASHSCOPE_API_KEY=${DASHSCOPE_API_KEY:-}`、`EMBEDDING_BASE_URL`/`RERANK_BASE_URL`/`CHAT_BASE_URL`（默认公共端点）；
- 镜像（`backend/Dockerfile`，构建上下文为仓库根）：`frontend-build`（`node:20-alpine` + corepack/pnpm 10.30.3，`pnpm build`，可覆盖 `NPM_REGISTRY`）→ `backend-build`（`maven:3.9-eclipse-temurin-21`，先 `dependency:go-offline` 做依赖层缓存，再 `mvn -B -ntp -DskipTests package`，可覆盖 `MAVEN_MIRROR_URL`）→ `runtime`（`eclipse-temurin:21-jre-alpine`，`adduser` 建非 root `app`，`/app/app.jar`、`/app/frontend/dist`、`/app/data/documents`，`HEALTHCHECK` 每 15s `wget -qO- http://127.0.0.1:8080/health`，`ENTRYPOINT java -XX:MaxRAMPercentage=75.0 -jar /app/app.jar`）；基础镜像均可通过 `DOCKER_NODE_IMAGE` / `DOCKER_MAVEN_IMAGE` / `DOCKER_JRE_IMAGE` 覆盖；
- 数据卷：`grounded_pgdata`（数据库）、`grounded_redisdata`（Redis AOF）、`grounded_data`（上传原件，挂 `/app/data`）；`docker compose down` 保留卷，`down -v` 删除；
- 前端静态资源：镜像内 `/app/frontend/dist`（构建阶段产出）优先，jar 内 `classpath:/static/` 兜底；
- CI（`.github/workflows/ci.yml`）：`backend`（`mvn -B -ntp -f backend/pom.xml test`）、`frontend`（Node 20 + pnpm，`pnpm install --frozen-lockfile` + `pnpm build`）、`docker`（`docker build -f backend/Dockerfile -t grounded-kb-app:ci .`，依赖前两者）。

## 11. 文档状态机

```mermaid
stateDiagram-v2
    [*] --> UPLOADED
    UPLOADED --> PARSING: 自动触发 / 手动重试
    FAILED --> PARSING: 手动重试 POST /api/documents/{id}/parse
    PARSING --> CHUNKED: 解析 + 切块 + 入库
    CHUNKED --> EMBEDDED: 向量化
    PARSING --> FAILED: 解析/切块异常
    CHUNKED --> FAILED: 向量化异常
    UPLOADED --> FAILED: 服务重启恢复
    CHUNKED --> FAILED: 服务重启恢复
```

删除（`DELETE /api/documents/{id}`）：`document` 行删除后进入终态（不再出现在列表/详情，重复删除 404）；`document_chunk` 通过显式删除清理（不依赖外键级联）；与进行中的异步解析并发时，异步任务后续写入可能失败或影响 0 行，失败只记日志（以 `DocumentService.deleteDocument` 注释为准）。

## 12. 数据模型（Flyway V1~V5）

```text
document(id, original_name, storage_key, content_type, size_bytes,
         status, error_message, embedded_at, created_at, updated_at)
document_chunk(id, document_id, chunk_index, content, token_count,
               metadata jsonb, embedding vector(1024), created_at)
         UNIQUE(document_id, chunk_index)
conversation(id, summary, summarized_until, created_at, updated_at)            -- V5
chat_message(id, conversation_id FK→conversation ON DELETE CASCADE, role,
             content, citations jsonb, refused, cached, rewritten_query,
             created_at)                                                        -- V5
flyway_schema_history（Flyway 自带）
```

- V1 建三张表；V2 `stored_path → storage_key`（存储从本地盘切换到 OSS）；V3 加 `embedded_at` + HNSW 余弦索引；V4 删除未使用的 `qa_session`；V5 新增 `conversation` 与 `chat_message`（多轮会话）；
- `metadata` 用 jsonb 存 `heading/page` 等块信息，写入时 `CAST(? AS jsonb)`；`citations` 用 jsonb 存 assistant 消息的引用列表；
- `embedding` 为 `vector(1024)`，与 DashScope `qwen3.7-text-embedding` 输出维度一致；
- 缓存/限流键在 Redis 中，不在 PostgreSQL：`kb:answer:{version}:{sha256}`、`kb:cache:version`、`kb:ratelimit:{group}:{ip}`。

## 13. 关键设计取舍（面试常问）

| 问题 | 方案 | 为什么 / 代价 |
|---|---|---|
| 并发重复解析 | 状态即锁：CAS `UPDATE ... WHERE status IN (...)` | 不需要分布式锁；代价是多一次 UPDATE |
| 失败为什么还能看到状态 | 失败状态用独立事务落库 | 主事务回滚后仍能告知失败原因 |
| 文件与元数据一致性 | 先存储后 DB，插库失败删文件；删除先 DB 后静默删文件 | 避免孤儿文件；极端删失败靠日志兜底 |
| BM25 放在哪 | 应用层实现（CJK 单字 + 二元组），每次查询重建索引 | 小语料免引入 ES；规模化后换 ES/分词器 |
| 为什么不用消息队列 | 线程池 + 状态机已够，前端轮询 | 少一个中间件；代价是重启中断需恢复逻辑 |
| SSE 线程模型 | 独立池 + AbortPolicy + clientGone；收尾放 done 之后 | 不用 Tomcat 线程阻塞读流；断连即停止计费；不拖慢客户端 |
| 多轮历史怎么存 | PostgreSQL `conversation` + `chat_message`；摘要 + 最近消息 | 刷新/换设备可恢复（凭 conversationId）；摘要控制 prompt 长度；代价是摘要额外 LLM 调用 |
| 为什么多轮要改写 | 有历史时追问往往含指代（「它」「这个」），先改写成独立问题再检索 | 提升检索命中；失败回退原问题不阻断；代价是多一次 LLM 调用 |
| 缓存键为什么含 historyPrompt | 缓存在改写前查询；同一句追问在不同上下文含义不同 | 避免跨会话串答；对话推进后键自然变化；不改写即可命中缓存 |
| 缓存失效 | 版本号 `kb:cache:version` + 键前缀；语料变更 INCR | 无需扫描/删除旧键；旧键靠 TTL 过期；代价是短时双份缓存 |
| 缓存击穿/雪崩/穿透 | 仅做 TTL（答案 3600s / 拒答 60s）；**未做**分布式互斥锁、随机 TTL 抖动、布隆过滤器 | 如实记录为已知限制；`lock-ttl-ms`/`lock-wait-ms` 预留 |
| Redis 挂了怎么办 | `get` 当未命中、`put`/`bump` 吞异常；限流回退内存；默认 `NoOpAnswerCache` | 聊天/删除/上传不失败；代价是缓存命中率与多实例限流一致性下降 |
| 限流为什么用 Redis Lua ZSET 而非 INCR | ZSET 滑窗能精确表达「最近 N 秒内请求数」并算 `Retry-After`；INCR 固定窗口有临界突刺 | 多实例共享计数；代价是 Lua 脚本与每请求 O(log n) 的 ZSET 操作 |
| 限流 IP 怎么取 | `X-Forwarded-For` 首个，否则 `getRemoteAddr()` | 演示/可信代理后可用；直接信任可被伪造，生产需网关清洗 |
| Agent 为什么不做核心路径 | 工具循环增加延迟与不确定性，且依赖模型 function calling 兼容性 | 核心问答保持稳定、可评测、可降级；Agent 作为可选增强，无依据时仍拒答兜底 |
| Agent 怎么防死循环/保引用可信 | `max-steps=4`、空响应/无工具调用即停、未知/异常工具转错误文本；引用按 chunkId 去重全局重编号、缺标记补引用来源；**三档拒答**（有引用 / 非检索工具成功 / 其余拒答） | 控制成本与延迟；避免重复/跳号引用与无依据回答；同时允许「计算/时间」类问题无引用正常作答；代价是复杂多跳问题可能被步数上限截断 |
| Docker 镜像怎么瘦身/分层 | 多阶段构建（Node/Maven 构建层不进运行镜像）；Maven 依赖层缓存（`dependency:go-offline`）；JRE alpine 运行时；`-DskipTests`；`.dockerignore` 排除 node_modules/target/dist/docs | 运行镜像小、构建可缓存；代价是镜像内不跑测试（由 CI 负责） |
| CI 怎么设计 | backend test（Testcontainers 在 ubuntu-latest 可用）+ frontend build + docker build 三 job；评测/OSS 冒烟需真实凭据不默认跑 | 覆盖编译/测试/构建；代价是未覆盖真实模型评测与容器启动验收 |
| 本地存储 vs OSS | `StorageService` 抽象 + 配置切换；默认演示走本地（无凭据一键起）；OSS 仍支持 | 降低演示门槛；代价是本地单机、无多副本 |

## 14. 测试与验证基线

- **全量**：`mvn test` → 46 个测试类 / 346 用例 / 0 失败 / 0 错误 / 3 跳过（精确总数以 `VERIFICATION.md` 为准）；跳过项为 `EvaluationTest`（需 `-Deval.enabled=true`）与 `OssFileStorageSmokeTest`×2（需 `-Doss.smoke=true` 与真实 OSS 凭据）；Testcontainers 集成测试需本机 Docker；
- **P0–P3 新增覆盖**：多轮会话（`ConversationServiceTest`、`ConversationControllerTest`、`ConversationControllerDisabledTest`）、缓存（`QaCacheServiceTest`、`CacheConfigTest`、`RedisInfraIntegrationTest`）、Agent（`AgentServiceTest` 27 个用例：工具循环、三档拒答、引用去重全局编号、未知/异常工具、`maxSteps` 上限、LLM 失败兜底等；`AgentControllerTest`、`AgentControllerDisabledTest`、`KnowledgeSearchToolTest`、`CalculatorToolTest`、`CurrentTimeToolTest`）、限流（`RateLimitFilterTest`、`RateLimitIntegrationTest`、`RateLimitConfigTest`、`RedisSlidingWindowRateLimiterTest`、`SlidingWindowRateLimiterTest`）、可观测性（`TraceIdFilterTest`）、本地存储与删除（`LocalFileStorageTest`、`StorageConfigTest`、`DocumentServiceTest`、`DocumentControllerTest`）、整栈（`RedisEnabledStackIntegrationTest`：真实 Redis + PostgreSQL，覆盖缓存命中、Redis 限流 429 与 traceId、删除 bump 版本与本地文件删除、上传写本地目录）；
- **前端**：`pnpm build` 通过（18 modules，约 103 KB JS / 17.6 KB CSS，gzip 约 39.5 / 4.4 KB）；
- **评测**：`backend/eval/report.{md,json}` 为 P0–P3 之前的 25 题 3 策略离线检索评测（Recall@5 1.0、MRR@10 A 0.925 / B 0.910 / C 0.975、引用准确率 88.9%、拒答 25/25、P95 约 12.8s），**新功能合入后未重跑**；未实现 LLM-as-judge / RAGAS；
- **未在本文档宣称的验证**：Docker 镜像实际构建/Compose 启动/容器健康检查与真机问答的端到端验收（由部署环境按 `DEMO.md` 演示脚本 v2 执行并记录）；真实 `qwen3.7-flash` function calling 兼容性（以实测为准）。

## 15. 部署形态与已知限制

- 单机/单容器：`app`（8080）+ PostgreSQL/pgvector（5432）+ Redis（6379）+ 前端 `dist` 由后端托管；本地开发可用 `docker compose up -d postgres redis` 后 `mvn spring-boot:run`；
- 环境变量：`DASHSCOPE_API_KEY`（必填）；本地存储无需 OSS 凭据（`STORAGE_TYPE=local`、`OSS_ENABLED=false`）；若用 OSS 则 `ALIYUN_OSS_ACCESS_KEY_ID/SECRET`；工作空间网关地址可用 `*_BASE_URL` 覆盖；`APP_PORT`（compose）、`SERVER_PORT`（后端）可改端口；
- 限制：未实现 LLM-as-judge/RAGAS 与防击穿锁；Agent 不落库/不流式/依赖工具调用模型，且拒答为「有引用 / 非检索工具成功 / 其余拒答」三档；删除无前端 UI；Redis 限流/缓存异常时降级但能力下降；BM25 为内存版；评测语料较小且未重跑；Docker 端到端验收待部署环境确认。
