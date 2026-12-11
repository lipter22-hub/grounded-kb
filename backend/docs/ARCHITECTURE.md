# 系统架构与关键设计

> 配套阅读：[README](../README.md)（启动与接口）、[DEMO](DEMO.md)（5 分钟演示脚本）、[INTERVIEW](INTERVIEW.md)（面试问答）、[RESUME](RESUME.md)（简历描述）。
> 本文数字均来自真实运行：后端 133 个测试（130 通过 + 3 默认跳过）；评测 25 题 / 6 篇文档 / 约 40 个切块。

## 1. 总体架构

```mermaid
flowchart LR
    FE["浏览器<br/>Vue 3 + Vite<br/>文档管理 / 知识问答 / 评测报告"]
    RL["限流 Filter<br/>默认 120/min，问答 20/min"]
    FC["Controller 层<br/>Document / Retrieval / Chat / Evaluation"]
    SV["Service 编排<br/>上传 · 处理管道 · 检索 · 问答"]
    EX["线程池<br/>documentExecutor / chatExecutor / retrievalExecutor"]
    DB[("PostgreSQL + pgvector<br/>document · document_chunk")]
    OSS[("阿里云 OSS<br/>私有 Bucket 原件")]
    DS["DashScope 工作空间网关<br/>Embedding / Rerank / LLM"]
    FE -->|"HTTP / SSE"| RL --> FC --> SV
    SV --> EX
    SV --> DB
    SV --> OSS
    SV --> DS
```

- 单体服务，单机部署：Vue 3 构建产物 `dist/` 由 Spring Boot 直接托管，接口同源；
- 外部依赖只有三样：PostgreSQL（pgvector 扩展）、阿里云 OSS（私有桶）、DashScope 模型网关；
- 读请求走 HTTP，问答有同步 `POST /api/chat` 和流式 `POST /api/chat/stream`（SSE）两种形态。

## 2. 上传 → 可检索（异步处理管道）

```mermaid
sequenceDiagram
    participant U as 用户
    participant API as DocumentController
    participant S as DocumentService
    participant O as OSS
    participant Q as documentExecutor
    participant P as DocumentProcessingService
    participant DB as PostgreSQL
    participant E as DashScope
    U->>API: POST /api/documents (multipart)
    API->>S: upload(file)
    S->>S: 校验大小 / 扩展名 / 文件头 / 文件名清洗
    S->>O: store() → 返回 storage_key
    S->>DB: insert document(status=UPLOADED)
    S->>Q: parseAsync(id)
    S-->>API: 200（UPLOADED）
    Q->>P: process(id)
    P->>DB: CAS：UPLOADED/FAILED → PARSING
    P->>O: open(storage_key) → 字节流
    P->>P: 解析（PDF/Word/文本）→ ParsedBlock
    P->>P: 切块（500 字 / 重叠 50 / 句末回退）→ Chunk
    P->>DB: 事务：删旧 chunk → 插 chunk → CHUNKED
    P->>E: embedding（10 条/批，失败退避重试）
    P->>DB: 事务：写 embedding → EMBEDDED
    Note over P,DB: 任一步失败 → FAILED + error_message，可手动重试
```

关键点：

1. HTTP 只做「收件 + 登记 + 派活」，解析/向量化全部异步，前端轮询状态；
2. 进入处理前用 CAS 抢占（`WHERE status IN ('UPLOADED','FAILED')`），并发触发不会重复处理；
3. 写 chunk 与改状态在同一事务；失败状态用独立事务落库，避免永远卡在 PARSING；
4. 服务重启时，`StaleDocumentRecovery` 把 UPLOADED/PARSING/CHUNKED 置 FAILED 并写明原因，之后可手动重试。

## 3. 问答链路（混合召回 → Rerank → 引用 → 流式生成）

```mermaid
sequenceDiagram
    participant U as 用户
    participant C as ChatController
    participant CS as ChatService
    participant R as RetrievalService
    participant DB as PostgreSQL(pgvector)
    participant K as BM25(内存索引)
    participant E as Embedding
    participant RR as Rerank
    participant L as qwen3.7-flash
    U->>C: POST /api/chat/stream
    C->>CS: stream(question)
    CS-->>U: SSE 连接（meta / token / done / error）
    CS->>E: embed(question)
    par 两路并行召回
        CS->>DB: 向量余弦 top 20
    and
        CS->>K: BM25 top 20（CJK 单字 + 相邻二元组）
    end
    CS->>CS: RRF 融合（k=60）
    CS->>RR: Rerank 取 top-k=5
    CS->>CS: 拒答判定（Rerank 分 < min-score；降级时用向量分 < min-vector-score）
    CS->>L: prompt =【资料】[n] +【问题】
    L-->>CS: 流式 token
    CS-->>U: token 事件（检测到 clientGone 立即停止消费）
    CS-->>U: done 事件（answer + citations + latencyMs）
```

关键点：

1. 引用编号 `[n]` 与 Rerank 后的 chunk 一一绑定，prompt 里只给这些编号，前端点击可看原文；
2. 拒答两条路径：阈值直接拒答（不调用 LLM）、模型输出拒答文案后统一标记 `refused=true`；
3. SSE 由固定池（core8/max16/queue200，`AbortPolicy`）执行，队列满立即回 `error` 事件；客户端断开置 `clientGone`，停止消费模型流避免继续计费；
4. 检索阶段已并行化，实测 embed 150~280ms、两路召回 5~13ms，端到端耗时主要在 LLM 生成。

## 4. 文档状态机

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

## 5. 数据模型（Flyway V1~V4）

```text
document(id, original_name, storage_key, content_type, size_bytes,
         status, error_message, embedded_at, created_at, updated_at)
document_chunk(id, document_id, chunk_index, content, token_count,
               metadata jsonb, embedding vector(1024), created_at)
         UNIQUE(document_id, chunk_index)
flyway_schema_history（Flyway 自带）
```

- V1 建三张表；V2 `stored_path → storage_key`（存储从本地盘切换到 OSS）；V3 加 `embedded_at` + HNSW 余弦索引；V4 删除未使用的 `qa_session`；
- `metadata` 用 jsonb 存 `heading/page` 等块信息，写入时 `CAST(? AS jsonb)`；
- `embedding` 为 `vector(1024)`，与 DashScope `qwen3.7-text-embedding` 输出维度一致。

## 6. 关键设计取舍（面试常问）

| 问题 | 方案 | 为什么 / 代价 |
|---|---|---|
| 并发重复解析 | 状态即锁：CAS `UPDATE ... WHERE status IN (...)` | 不需要分布式锁；代价是多一次 UPDATE |
| 失败为什么还能看到状态 | 失败状态用独立事务落库 | 主事务回滚后仍能告知失败原因 |
| 文件与元数据一致性 | 先 OSS 后 DB，插库失败删对象 | 避免孤儿文件；极端删失败靠日志兜底 |
| BM25 放在哪 | 应用层实现（CJK 单字 + 二元组），每次查询重建索引 | 小语料免引入 ES；规模化后换 ES/分词器 |
| 为什么不用消息队列 | 线程池 + 状态机已够，前端轮询 | 少一个中间件；代价是重启中断需恢复逻辑 |
| SSE 线程模型 | 独立池 + AbortPolicy + clientGone | 不用 Tomcat 线程阻塞读流；断连即停止计费 |
| 限流 | 单机内存滑动窗口（IP + 接口分组） | 演示够用；多实例要换 Redis |
| 启动恢复 | 扫描 PARSING 等状态置 FAILED | 不卡死；不自动续跑（可再手动重试） |
| 延迟优化 | 向量/BM25 并行 + 阶段日志 | 检索已不是瓶颈，进一步要动 LLM 侧 |

## 7. 部署形态与已知限制

- 单机：`backend`（8080）+ PostgreSQL/pgvector（5432）+ 前端 `dist` 由后端托管；
- 环境变量：`ALIYUN_OSS_ACCESS_KEY_ID/SECRET`、`DASHSCOPE_API_KEY`；工作空间网关地址可用 `*_BASE_URL` 覆盖；
- 测试：133 个（130 通过 + 3 默认跳过：2 个 OSS 冒烟 + 1 个真实评测），集成测试用 Testcontainers `pgvector/pgvector:pg17`；
- 限制：无 Dockerfile/CI/OpenAPI；无多轮会话；BM25 为内存版；限流单机；评测语料较小（数字仅作策略横向对比）。
