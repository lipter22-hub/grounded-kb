# 面试高频问题与答题准备

> 用途：把「面试官会问什么」提前落成清单，每完成一个 Day 就补对应答案和数据。
> 图例：✅ 现在就能如实回答；⏳ 等后续补齐；❌ 还没做（**不要吹**）。
> 原则：只说真做过的；所有数字必须来自真实运行；每个答案尽量带「为什么 / 取舍 / 踩过的坑」。

## 0. 30 秒项目自述（背熟）

> 知源知识库是一个文档检索增强问答（RAG）平台：用户上传 PDF/Word/Markdown/TXT，系统解析、切块、向量化，
> 用「向量 + BM25 混合召回 + Rerank」找依据，再让大模型带 `[n]` 引用回答；检索不到时明确拒答。
> 我重点做了三件事：① 上传→解析→切块的异步管道与状态机，保证并发安全和失败可重试；
> ② 混合召回、Rerank 与引用溯源的问答链路；③ 自建评测集和可复现的评测流水线（25 题、三组策略对比、引用错误可定位）。
> P0–P3 增强：多轮会话 + Query Rewrite + Redis 答案缓存（NoOp 降级）、轻量工具调用 Agent（可选增强）、
> TraceId + Micrometer/Prometheus 可观测、Redis Lua 滑窗限流 + 内存回退、本地/OSS 双存储与文档删除、Docker 多阶段镜像 + Compose + CI + 压测脚本。
> 技术栈：Java 21、Spring Boot 3.5、MyBatis-Plus、PostgreSQL + pgvector、Redis、Flyway、阿里云 OSS / 本地存储、DashScope、Testcontainers、Vue 3 + Vite、Docker、GitHub Actions。
> 工程现状：后端 46 个测试类 / 346 个用例（0 失败 / 0 错误 / 3 默认跳过；精确总数见 `VERIFICATION.md`），前端三页已联调；评测仍为 25 题旧结果（P0–P3 后未重跑），未做 RAGAS/LLM-judge。

## 1. 开场（必问 3 问）

| # | 问题 | 答题要点 | 状态 |
|---|---|---|---|
| 1 | 介绍一下这个项目 | 第 0 节 30 秒版 + 「链路完整 + 有评测数据 + 引用可溯源」 | ✅ |
| 2 | 为什么做这个项目 / 解决什么问题 | 团队文档散、关键词搜不到、直接问 LLM 会瞎编 → 检索 + 引用 + 拒答 | ✅ |
| 3 | 你负责哪部分 / 做了多久 | 个人项目 0→1，按 10 天计划推进；每天产出见 README 进度 | ✅ |

## 2. 架构与选型

| # | 问题 | 答题要点 | 状态 |
|---|---|---|---|
| 1 | 为什么 PostgreSQL + pgvector，不选 Milvus/ES/Qdrant？ | 目标规模几十~几百份文档；与业务表同库、省中间件、事务简单；量级上去再评估专用向量库 | ✅ |
| 2 | 为什么不拆微服务？ | 单人项目、单链路；拆了只增加部署和调用开销 | ✅ |
| 3 | 为什么用线程池而不是 MQ？ | 解析是进程内耗时任务，线程池足够；MQ 面向跨服务/削峰/持久化，目前不需要；解析池 queue=200 满了走 CallerRuns 拖慢上传（已知取舍），SSE 池用 `AbortPolicy` 快速失败 | ✅ |
| 4 | 为什么 MyBatis-Plus 不用 JPA？ | SQL 可控、pgvector/jsonb 自定义 SQL 方便（`CAST(? AS vector)`、`CAST(? AS jsonb)`） | ✅ |
| 5 | 为什么用 Flyway？ | 表结构版本化、Testcontainers 每次自动建表；改结构加新版本而不是改历史脚本（V1 建表、V2 列改名、V3 加 embedded_at+HNSW、V4 删 qa_session、V5 加 conversation/chat_message） | ✅ |
| 6 | Redis 用在哪？ | ① 答案缓存（`kb:answer:{version}:{sha256}`，TTL 3600s/拒答 60s，`kb:cache:version` INCR 失效）；② 分布式限流（Lua ZSET 滑窗，`kb:ratelimit:{group}:{ip}`）。`app.redis.enabled` 默认 false → 缓存走 `NoOpAnswerCache`、限流走内存；Compose 中 `REDIS_ENABLED=true`。Redis 异常时缓存降级、限流回退内存 | ✅ |
| 7 | 并发上传 100 个文档会怎样？ | HTTP 线程只做校验+落 OSS+插库（快），解析进队列 core2/max4/queue200；再多走 CallerRuns 拖慢上传 | ✅ |
| 8 | 文档量从 100 涨到 10 万，哪里先撑不住？ | 单机解析与 BM25 内存索引先撑不住；答案：MQ 化任务、解析 worker 扩展、ES 替代应用层 BM25、向量索引分片 | ✅ |

## 3. 数据链路与工程细节

| # | 问题 | 答题要点 | 状态 |
|---|---|---|---|
| 1 | 上传做了哪些校验？ | 空文件 400、超 20MB 413、扩展名白名单 415、文件名路径穿越清洗、**文件头校验**（pdf `%PDF-`、docx zip 头，改名假文件直接 400） | ✅ |
| 2 | 上传后为什么先返回 UPLOADED？ | 解析慢不能让 HTTP 挂着；只做收件+登记+派活，前端轮询 `GET /api/documents/{id}` 看状态 | ✅ |
| 3 | 同一文档并发触发两次解析，会重复插 chunk 吗？ | 不会：`UPDATE document SET status='PARSING' WHERE id=? AND status IN ('UPLOADED','FAILED')`（CAS），0 行则跳过 | ✅ |
| 4 | 解析失败怎么处理？重试会不会脏数据？ | 独立事务写 FAILED+error_message（中文提示优先、截断 500）；重试只允许 UPLOADED/FAILED；事务内先删旧 chunk→插新→改状态 | ✅ |
| 5 | 为什么切块写库要事务？失败落库为什么独立事务？ | chunk 与状态必须一致；失败时主事务已回滚，独立事务保证失败状态落库（否则永远卡 PARSING） | ✅ |
| 6 | 文件存 OSS/本地、元数据存 DB，一致性怎么保证？ | 先存储后插库，插库失败删除已存文件（`deleteQuietly`）避免孤儿；删除时先删 DB 行再静默删文件；`StorageService` 抽象下 `LocalFileStorage`（`yyyy/MM/dd/<uuid>.<ext>`、防路径穿越）与 `OssFileStorage` 语义对齐，按 `app.storage.type` 切换 | ✅ |
| 7 | JSONB 写入踩过什么坑？ | `column metadata is of type jsonb but expression is of type character varying` → `@Insert` 里 `CAST(#{metadataJson} AS jsonb)` | ✅ |
| 8 | 测试怎么写的？ | 单元 Mockito；集成 Testcontainers `pgvector/pgvector:pg17` + Flyway；异步用 `awaitStatus` 轮询；无 Docker 自动跳过；DashScope 客户端用 JDK 内置 HttpServer 模拟 | ✅ |
| 9 | OSS 安全怎么做的？ | RAM 子账号 AK（环境变量）+ 最小权限（bucket 私有，只 Put/Get/Delete）；冒烟测试默认跳过 | ✅ |
| 10 | 服务重启时 PARSING 的文档怎么办？ | `StaleDocumentRecovery`（ApplicationRunner）启动时把 UPLOADED/PARSING/CHUNKED 置 FAILED 并写明原因，之后可手动重试 | ✅ |

## 4. RAG 核心

### 切块

| # | 问题 | 答题要点 | 状态 |
|---|---|---|---|
| 1 | 500 字 / 重叠 50 怎么定的？依据？ | 中文语义密度下 300~800 字常见；重叠保证句子不跨块断；当前由经验+段落结构定，语料太小**没有做参数扫描**（如实说） | ✅ |
| 2 | 切太大 / 太小分别什么后果？ | 太大：上下文稀释、命中但答案缺重点；太小：语义残缺、召回噪声、引用碎片化 | ✅ |
| 3 | 按段落/标题切 vs 固定长度切？ | 先按「页/标题」合并段，再在段内滑动（500/50），24 字下限兜底，块带 heading/page metadata | ✅ |
| 4 | 表格、代码块怎么处理？ | Word 表格整表为一块（行内 ` \| `、行间换行）；Markdown 标题作为 heading 元数据 | ✅ |

### Embedding 与向量索引

| # | 问题 | 答题要点 | 状态 |
|---|---|---|---|
| 5 | 为什么选 DashScope？1024 维怎么定？ | 中文效果好、有免费额度、OpenAI 兼容接口好接；1024 维（pgvector 支持）；**模型名写进配置**，换模型需整库重算向量 | ✅ |
| 6 | 批量 embedding 怎么调？失败重试？ | 10 条/批；429/5xx/超时指数退避重试（最多 3 次）；幂等靠 (document_id, chunk_index) 唯一约束 + 重跑先删后插 | ✅ |
| 7 | 文档更新/删除后向量怎么同步？ | 重试接口先删旧 chunk 再重算；`DELETE /api/documents/{id}` 删 `document_chunk` + `document` + 本地/OSS 文件 + bump 缓存版本（不存在 404；与并发解析的竞态以 `DocumentService.deleteDocument` 注释为准；前端暂无删除按钮）；删除后旧答案缓存因版本变化失效 | ✅ |
| 8 | pgvector 用 HNSW 还是 IVFFlat？参数？ | V3 建 HNSW 余弦索引，当前用默认参数、未调优；数据量大时再调 `m/ef_construction/ef_search` | ✅ |

### 检索与回答

| # | 问题 | 答题要点 | 状态 |
|---|---|---|---|
| 9 | 为什么向量 + BM25 混合？ | 纯向量对专有名词/编号不敏感，BM25 精确匹配关键词；但小语料下实测混合 MRR 反而略低（0.910 vs 0.925），噪声被 RRF 放大，如实说 | ✅ |
| 10 | RRF 公式？为什么不用分数加权？ | `RRF(d)=Σ 1/(k+rank_i(d))`，k=60；两路分数量纲不同，排名融合更稳 | ✅ |
| 11 | top-k 怎么定？融合后取多少进 Rerank？ | 两路各取 20 粗排 → RRF 融合 → Rerank 取 top-k（默认 5）；参数可配 | ✅ |
| 12 | 引用溯源怎么实现？ | Rerank 后的块编号 `[1]..[n]` 拼进 prompt，只允许引用传入编号；响应 `citations[]` 带回文档名/块序号/标题/原文 | ✅ |
| 13 | 检索不到怎么拒答？阈值怎么定？ | ① Rerank 最高分 < `min-score` 或没有候选→直接拒答不调 LLM；② 模型自己输出拒答文案→`refused` 归 true；③ Rerank 降级时用向量分 < `min-vector-score` 兜底 | ✅ |
| 14 | 怎么防幻觉 / 编造引用？ | 限制只许引用给定块 + prompt 强约束 + 引用准确率指标兜底；prompt 两次迭代把不匹配从 4 处降到 2 处 | ✅ |
| 15 | 多轮对话怎么处理？ | 已实现：`conversation` + `chat_message`（V5）持久化；`historyPrompt` = 摘要 + 最近 `max-history-messages`（默认 6）条；消息数达 `summary-threshold`（默认 8）时把较早消息摘要进 `conversation.summary`、保留最近 `summary-keep`（默认 4）条；有历史且 `rewrite-enabled` 时用 LLM 把追问改写为独立问题，失败/空/与原文相同回退原问题（`rewrittenQuery=null`）；详见第 13 节 | ✅ |
| 16 | SSE 为什么不用 WebSocket？ | 单向流式，SSE 基于 HTTP 简单（POST 用 fetch+ReadableStream 读）；WebSocket 适合双向 | ✅ |

## 5. 评测（最能区分真假）

| # | 问题 | 答题要点 | 状态 |
|---|---|---|---|
| 1 | 评测集多少条？怎么构造、怎么标注？ | 25 条（20 可回答 + 5 应拒答），从 6 篇样例文档派生，人工标注标准关键词/相关文档/是否拒答 | ✅ |
| 2 | Recall@5、MRR 公式？ | `Recall@k = 召回相关数 / 标准相关数`；`MRR = mean(1/rank_first_relevant)` | ✅ |
| 3 | 引用准确率怎么算？ | 只统计答案里**实际出现**的 `[n]`，其来源 chunk 是否「文档名一致 + 含标准关键词」；当前 24/27 = 88.9% | ✅ |
| 4 | 三组策略提升多少？ | 纯向量 MRR 0.925 / +BM25 0.910 / +Rerank 0.975（Recall 均饱和 1.0）；引用 88.9%、拒答 25/25、P95 12800ms | ✅ |
| 5 | 指标低怎么办？怎么定位？ | 先 Recall（召回问题）→ MRR/Rerank（排序问题）→ 引用明细（引用问题）→ 生成（prompt 问题）；`eval/report.md` 带逐题与引用不匹配明细 | ✅ |
| 6 | P95 延迟多少？瓶颈？ | 12800ms（Day9 并行检索后重跑，单次总耗时 222s）；检索阶段已并行（embed 150~280ms、两路召回 5~13ms），瓶颈在 LLM 生成（单题 `llmMs` ≈ 5~8s）；有 `retrieveMs/llmMs` 阶段日志 | ✅ |

## 6. 性能、可靠性与成本

| # | 问题 | 答题要点 | 状态 |
|---|---|---|---|
| 1 | 一次问答耗时拆解？ | `retrieveMs`（embedding+并行召回+RRF）与 `llmMs` 已落日志；未做系统性基准，不编细分数字 | ✅ |
| 2 | token 成本怎么算、怎么省？ | 控制 top-k 与块大小、复用 embedding、**高频问题 Redis 缓存**（命中不调 Embedding/Rerank/LLM，拒答短 TTL 60s 也缓存）；`token_count` 是估算值 | ✅ |
| 3 | 限流做了吗？ | 做了：`RateLimitFilter` 按 IP+分组（`chat` 20/60s、`default` 120/60s），`app.rate-limit.redis-enabled`（默认继承 `app.redis.enabled`）为 true 时用 Redis Lua ZSET 滑窗（`kb:ratelimit:{group}:{ip}`），Redis 异常回退内存滑窗；超限 429 + `Retry-After` + `X-Trace-Id`，计入 `kb.rate_limit.rejected{group}` | ✅ |
| 4 | 服务重启 PARSING 怎么办？ | 启动恢复置 FAILED + 可重试；无运行时定时扫描（遗留） | ✅ |
| 5 | 日志/监控/告警？ | `TraceIdFilter` 透传/生成 `X-Trace-Id`（`^[A-Za-z0-9._-]{1,64}$`，否则 32 位 hex）写入 MDC 与响应头，日志 pattern 带 `[%X{traceId:-}]`；Micrometer 5 个指标（`kb.qa.requests`/`kb.qa.latency`/`kb.qa.cache`/`kb.agent.steps`/`kb.rate_limit.rejected`）+ `/actuator/prometheus`；Actuator 关闭 `show-details`；无完整 APM/告警 | ✅ |
| 6 | AK 泄露的处置？ | RAM 控制台禁用并轮换；代码/配置不存 AK；bucket 私有可减轻影响 | ✅ |

## 7. 验证真伪 + 可能的手撕题

**常见追问**

- 「讲一个你卡了很久的 bug」——准备 3 个真实故事：
  1. pgvector 镜像拉取失败（Docker Hub 受限 → 换镜像源/切 pg17 本地方案）；
  2. JSONB 插入报类型不匹配（varchar → jsonb）→ 查 PostgreSQL 转换规则，用 `CAST(... AS jsonb)`；
  3. 切块测试期望与算法不符：句末回退窗口与硬窗口边界不一致（`AAAA。BBBB。CCCC。DDDD。` 被按 20 字窗口切开）。
- 「怎么保证接口幂等？」→ CAS 状态更新 + (document_id, chunk_index) 唯一约束。
- 「线上出问题你怎么定位？」→ 状态机 + 日志（id/key/阶段耗时）+ 失败重试接口 + 集成测试复现。

**可能手撕**：切块函数（滑动窗口+句末回退）、RRF 融合、SSE 逐字输出、CAS 更新 SQL、MyBatis-Plus `lambdaUpdate().eq().in()` 写法。

## 8. 危险区（现在就要避免）

1. 不要吹没做的功能：RAGAS/LLM-judge、分布式防击穿锁/缓存预热、前端删除按钮、Agent 落库/流式/步骤持久化、OpenAPI、登录鉴权、评测重跑都**没做**；多轮会话、删除 API、Dockerfile/CI、Redis 缓存+限流已做，但 Docker 端到端验收以部署环境实测为准。
2. 不要编数字：Recall/延迟/文档数一追问构造方法就露馅。
3. 不要说「上了 Milvus / 微服务 / MQ」：实际单体 + pgvector + 线程池，能讲清「为什么这个规模不需要」反而加分。
4. 讲不出细节 = 白写：CAS、事务边界、JSONB CAST、切块参数、@Async 代理坑、SSE 客户端断开取消。
5. 每个设计都说得出「为什么这样」，尤其是「评测语料小、结论有限」要主动承认。

## 9. 准备清单（Day 9 完成）

- [x] 架构图、完整链路图、状态机与数据模型：`docs/ARCHITECTURE.md`；评测指标表见 `README.md`「评测」
- [x] 本文主要条目已按真实实现更新
- [x] 3 分钟自述稿（`docs/RESUME.md`）+ 演示彩排（`docs/DEMO.md` 第 10 节彩排记录）
- [x] bug 故事 + 取舍故事（见第 7 节与 `docs/ARCHITECTURE.md` 取舍表）
- [ ] `mvn test` 全绿截图、接口演示截图（Day 10 彩排时补）
- [x] 简历项目描述 3~5 行：`docs/RESUME.md`

## 10. 进度记录

| 日期 | 补充内容 | 备注 |
|---|---|---|
| 2026-12-11 | 建文档：Day1-2 相关可答 | — |
| 2026-12-11 | 补 Day3-7：Embedding/Rerank/检索/评测/限流/恢复，模型名与真实数字对齐 | 133 测试 |
| 2026-12-11 | 补代码审查加固与已知限制（见第 11、12 节） | 引用 88.9% |
| 2026-12-11 | 补 SSE 边界测试并重跑评测（并行检索后） | 133 测试；P95 12800ms |
| 2026-12-14 | 补 P0–P3：多轮会话与改写、Redis 缓存、Agent、TraceId/指标、Redis 限流、本地存储、删除、Docker/Compose/CI/压测（见第 13 节） | 346 测试；评测未重跑 |

## 11. 代码审查加固记录（面试可当「工程质量」讲）

一次外部代码审查后按 P1/P2 修复（全部真实提交）：

- **P1 限流器内存**：key 永不删除 → 每 64 次请求全量清扫 + 活跃 key 上限 1 万、按最近活跃淘汰；
- **P1 SSE 线程模型**：core4/max8/queue50 + CallerRuns 会占 Tomcat 线程 → 改 core8/max16/queue200 + `AbortPolicy` 快速失败；客户端断开置 `clientGone` 停止消费 LLM 流（避免继续计费）；
- **P1 N+1 / 全表扫描**：文档列表 chunk 数 `GROUP BY` 批量查、summary 改库内聚合、分页 SQL 参数化；
- **P1 Rerank 降级拒答**：原来只有 Rerank 生效才判阈值 → 降级时用向量分 < `min-vector-score` 兜底；
- **P1 延迟**：向量召回与 BM25 并行（`retrievalExecutor`），日志加 `embedMs/recallMs/fusionMs/retrieveMs/llmMs`；
- **P1 配置脱敏**：默认值从个人工作空间域名改为公共 DashScope 端点，工作空间用环境变量覆盖；`enabled` 开关风格统一；
- **P2**：上传文件头校验、评测报告接口 classpath 回退、删死表（V4 drop qa_session）、删死代码、`token_count` 标注为估算；
- **当时未做/后续已补（P0–P3）**：Dockerfile/Compose/CI、Redis 限流、多轮会话、文档删除、本地存储、可观测性；**仍未做**：OpenAPI、完整 SPA fallback（无路由所以暂不需要）、RAGAS/LLM-judge、完整 APM/告警、登录鉴权。

## 12. 评测可信度怎么看（面试话术）

> 这组数字目前只能当「策略横向对比」，不能当能力证明：

1. 语料只有 6 篇 / 约 40 个 chunk，Recall@5 已饱和为 1.0，只有 MRR 有区分度；
2. 相关性判定 =「文档名相等 + 内容含任一标准关键词」，粒度粗，存在口径误伤（报告里已记录 Q17）；
3. 单次运行、无重复取均值，Rerank/LLM 有随机性（temperature 0.2），0.015 的 MRR 差异可能是噪声；
4. 引用准确率 88.9% 的分母只有 27 条引用。
5. 这组数字是 P0–P3 合入**之前**跑的；多轮/缓存/Agent 等新功能尚未重跑评测，不能把旧数字当成新版本成绩。

**它最大的价值不是数字，而是「有一套能自动跑、能复现、能定位引用错误的评测流水线」**——面试时这样讲比只报数字安全。

## 13. P0–P3 增强专题（多轮 / 缓存 / Agent / 可观测 / 限流 / 部署）

> 对应实现：`conversation/`、`cache/`、`agent/`、`metrics/`、`common/TraceIdFilter`、`common/ratelimit/`、`storage/LocalFileStorage`、`backend/Dockerfile`、`backend/docker-compose.yml`、`.github/workflows/ci.yml`、`scripts/loadtest.py`；设计细节见 [ARCHITECTURE](ARCHITECTURE.md) 第 4–10 节。
> 状态：✅ 已实现并写入代码/测试；⏳ 待实测或后续改进；❌ 未做（不要吹）。

### 13.1 多轮会话与 Query Rewrite

| # | 问题 | 答题要点 | 状态 |
|---|---|---|---|
| 1 | 为什么多轮要改写？ | 追问常带指代/省略（「它」「这个」「那支持吗」），直接拿原句去 Embedding/检索会偏题；先让 LLM 把「历史 + 追问」改写成独立、可检索的问题，再走原检索链路。触发条件：会话开启 + 有历史或摘要（`historyPrompt` 非空）+ `app.conversation.rewrite-enabled=true`；失败/空/与原文相同 → 回退原问题（`rewrittenQuery=null`），不报错、不阻断；只影响检索与生成用的 `effectiveQuestion`，缓存键仍用用户原问题 + 历史 + topK；写入会话的 user 消息仍是原问题。代价：未命中缓存的多轮请求多一次 LLM 调用 | ✅ |
| 2 | 历史怎么存？摘要怎么做？ | PostgreSQL 两张表（`V5__conversation.sql`）：`conversation`（id / summary / summarized_until / 时间）与 `chat_message`（conversation_id 外键级联、role、content、citations jsonb、refused、cached、rewritten_query）；每次问答（含缓存命中、拒答）追加 user + assistant 两条；`historyPrompt` = `conversation.summary` + 最近 `max-history-messages`（默认 6，夹 1~50）条消息，用于拼 prompt、Query Rewrite 输入、缓存键哈希；未摘要消息数 ≥ `summary-threshold`（默认 8）时，把「已有摘要 + 较早消息」交给 LLM 压成 ≤300 字摘要，保留最近 `summary-keep`（默认 4）条原文，推进 `summarized_until`；输入截断 8000 字符；摘要失败只 warn；SSE 场景放在 `done` 之后，不拖慢收尾；`app.chat.enabled=false` 时跳过摘要、历史照常读写 | ✅ |
| 3 | 为什么摘要 + 最近原文，而不是全量历史？ | 控制 prompt token 与延迟、避免长上下文稀释；近期细节保留原文、早期要点压缩；摘要 prompt 明确要求保留问题意图、关键事实/结论、文档名、未解决问题、不编造；代价是摘要可能丢细节，属于可接受取舍 | ✅ |
| 4 | 会话 id 为什么返回字符串？ | `conversation` 主键是 BIGSERIAL，JS 对超过 2^53 的整数会丢精度；同步/SSE 响应用字符串，`GET /api/conversations/{id}` 的详情里按数字返回；新会话由后端 `getOrCreate` 创建并回传真实 id（前端 localStorage 保存） | ✅ |

### 13.2 答案缓存（Redis）

| # | 问题 | 答题要点 | 状态 |
|---|---|---|---|
| 5 | 缓存键为什么含 `historyPrompt`？ | 缓存查询发生在 Query Rewrite **之前**（命中时连改写都省了）；同一句追问在不同对话上下文含义/正确答法不同，若只按问题+topK 会跨会话串答；键 = `kb:answer:{version}:{sha256(question + "\n" + historyPrompt + "\n" + topK)}`，固定长度、不泄露原文；含 topK 避免不同召回条数复用同一答案。代价：对话推进/换会话后键变化，命中率下降；同一原问题+相同历史下若改写结果变化会命中旧答案——这是「答案由问题+上下文+topK 决定」的假设取舍 | ✅ |
| 6 | 语料变更后缓存怎么失效？ | 版本键 `kb:cache:version` 作键前缀；文档解析/向量化/重解析/删除成功或失败都 `INCR`（`bumpVersion`）；旧键不扫描、不删除，靠 TTL 自然过期；bump 失败只 warn，不影响主流程 | ✅ |
| 7 | TTL 怎么定？拒答也缓存？ | 答案 `app.cache.ttl-seconds`=3600s；拒答 `negative-ttl-seconds`=60s（避免短时间重复打模型/检索，又不长期「记住不知道」）；命中缓存不调 Embedding / Rerank / LLM，`cached=true`，仍写会话消息（`cached=true`），可能触发摘要 | ✅ |
| 8 | 缓存击穿 / 雪崩 / 穿透怎么防？ | 如实说：**目前只做 TTL + 版本失效 + 降级**。防击穿（热点 key 过期瞬间并发回源）**未实现**：`app.cache.lock-ttl-ms`（5000）/`lock-wait-ms`（800）只是预留配置，同一问题并发未命中会各自调模型；雪崩（大量 key 同时过期）未做随机 TTL 抖动；穿透（不存在的 key 反复查）未做布隆过滤器/空值缓存。后续方案：SETNX 互斥 + 等待重查、TTL 加随机抖动、对检索无结果做短 TTL 空缓存 | ✅（边界如实说） |
| 9 | Redis 挂了怎么办？ | 默认 `app.redis.enabled=false` 时用 `NoOpAnswerCache`（不访问 Redis）；开启后 `get` 异常记 warn 当未命中、`put`/`bumpVersion` 吞异常，聊天/上传/删除都不失败；限流在 `app.rate-limit.redis-enabled=true` 时 Redis 异常回退内存 `SlidingWindowRateLimiter`。代价：Redis 故障期间缓存收益归零、多实例限流退化为单机各自计数 | ✅ |
| 10 | 为什么不做本地 Caffeine 一级缓存？ | 未实现；单机可用但多实例不一致、与版本失效联动复杂；当前优先复用 Redis（缓存 + 限流一套基础设施），默认关闭时用 NoOp 保证无 Redis 也能跑 | ⏳ 未做 |

### 13.3 限流与可观测性

| # | 问题 | 答题要点 | 状态 |
|---|---|---|---|
| 11 | Redis 限流为什么用 Lua ZSET 而不是 INCR？ | INCR 是固定窗口：窗口边界前后可能瞬间通过 2 倍限额（临界突刺），且拿不到精确「还要等多久」；ZSET 滑窗用 `ZREMRANGEBYSCORE` 清窗口外成员 + `ZCARD` 计数 + `ZADD` 记录本次，精确表达「最近 window 秒内请求数」，并可用最早成员过期时间算 `Retry-After`；Lua 脚本保证「清理 + 计数 + 写入」在 Redis 端原子执行，避免并发竞态。代价：每请求 O(log n) 的 ZSET 操作与脚本维护。`app.rate-limit.redis-enabled` 默认继承 `app.redis.enabled`；单机/未开 Redis 时用内存滑窗 | ✅ |
| 12 | 限流细节与边界？ | `RateLimitFilter` 仅拦 `/api/**`；`/api/chat` 前缀 → `chat` 组（默认 20 次/60s），其余 `/api/**` → `default` 组（默认 120 次/60s）；**`/api/agent/chat` 不以 `/api/chat` 开头，归 `default` 组**；IP 取 `X-Forwarded-For` 首个（无则 remoteAddr）——直接信任该头仅适用演示/可信代理；被拒 429 + `Retry-After` + `X-Trace-Id` + 统一 JSON，计入 `kb.rate_limit.rejected{group}`；Redis 滑窗键 `kb:ratelimit:{group}:{ip}`；内存滑窗每 64 次清扫 + 活跃 key 上限 1 万 | ✅ |
| 13 | TraceId 怎么贯穿？ | `TraceIdFilter`（最高优先级）读 `X-Trace-Id`，合法（`^[A-Za-z0-9._-]{1,64}$`）则复用，否则生成 32 位 hex；写入 MDC + 响应头 `X-Trace-Id`；日志 pattern `%5p [%X{traceId:-}]`；`RateLimitFilter` 在其后（`HIGHEST_PRECEDENCE+10`），429 也带 traceId；`finally` 里 `MDC.remove` 防线程池串号；SSE/异步线程不在同一 MDC，靠业务字段（conversationId 等）关联 | ✅ |
| 14 | 有哪些可观测指标？ | Micrometer + Prometheus：`kb.qa.requests{mode,refused,cached}` Counter、`kb.qa.latency{mode}` Timer、`kb.qa.cache{result=hit/miss}` Counter、`kb.agent.steps` Summary、`kb.rate_limit.rejected{group}` Counter；`/actuator/prometheus`、`/actuator/health`、`/actuator/metrics`；`show-details` 关闭；业务 `/health` 供容器 HEALTHCHECK；问答日志含 question/rewrittenQuery/conversationId/refused/retrieveMs/llmMs/latencyMs | ✅ |
| 15 | 为什么用 Micrometer 而不是自己埋点/ELK？ | 与 Spring Boot Actuator 原生集成、一行依赖接 Prometheus、指标命名/标签规范；当前规模不需要完整 APM/链路追踪（只有 traceId 日志关联），如实说 | ✅ |

### 13.4 轻量 Agent

| # | 问题 | 答题要点 | 状态 |
|---|---|---|---|
| 16 | Agent 工具循环怎么防死循环？ | `app.agent.max-steps`（默认 4，≤0 回落 4、>20 夹到 20）硬上限；模型返回空/无 `tool_calls` 即结束；未知工具/工具异常/参数非法转 `错误：...` 文本回传而不中断；LLM 异常/空返回提前结束；工具输出写入 `steps` 前截断 `tool-output-max-chars`（默认 300）；`knowledge_search` 的 topK 夹 1~10、未指定时用请求 topK；非检索工具输出以 `错误：` 开头不算成功 | ✅ |
| 17 | 怎么保证 Agent 引用可信？拒答怎么判？ | **拒答三档**（以当前 `AgentService` 为准）：① 过程收集到 `knowledge_search` 返回的非空 `citations` → `refused=false`；answer 优先用模型最后一次有效最终文本，缺 `[n]` 自动补「引用来源：[n] 文档名；…」，模型只给拒答/空文本或 `maxSteps` 未收敛则用引用片段摘要兜底（每段 160 字）；② 无引用，但 `calculator`/`current_time` 等非检索工具成功执行且模型给出有效最终文本 → `refused=false`，answer=模型文本，`citations=[]`（计算/时间类问题不需要知识库依据）；③ 其余（未调工具直接作答、检索无引用、工具全失败、模型只给拒答/空文本、LLM 首轮失败）→ `refused=true`，固定「知识库中未找到相关内容。」。引用只来自 `knowledge_search` 成功结果（工具报错不计），按 `chunkId` 去重 + 首次出现顺序全局重编号 `1..n`，改写后的 citations/summary 回填模型；`calculator`/`current_time` 不产生引用；`knowledge_search` 另有与 `ChatService.shouldRefuse` 同款相关性门槛（Rerank 分 < `min-score` 或降级时向量分 < `min-vector-score` → 空 citations + note），知识库外问题（天气/量子纠缠）因此落档③拒答而非用弱相关片段兜底 | ✅ |
| 18 | 如果模型不支持 function calling 怎么办？ | 当前**没有自动回退**：Agent 走 DashScope 兼容 `/chat/completions` 的 `tools`/`tool_calls`；需用支持工具调用的模型（如 `qwen3.7-flash`，**以实测为准**）；模型不支持 tools 返回 400 时，`AgentService` 捕获 LLM 异常后结束循环并按三档规则拒答（日志 warn、`steps` 可能为空，响应 `refused=true` 而非 400），需在 `app.chat.model`（`CHAT_MODEL`）切换；`app.agent.enabled=false` 时 Agent 接口 404；`app.chat.enabled=false` 时 503。后续可做「400 → 提示切模型或降级普通问答」 | ⏳ 待实测 |
| 19 | 为什么不把 Agent 做成核心问答路径？ | 核心路径要稳定、可评测、可降级：固定链路检索 → Rerank → 引用 → 拒答，延迟可控、25 题评测口径明确；Agent 多轮工具调用增加延迟与不确定性，强依赖模型 function calling 兼容性；Agent 也**不写会话、不流式、不持久化步骤**，定位是「工具增强的可选模式」，失败/无依据仍拒答兜底，不影响 `/api/chat` 主链路 | ✅ |
| 20 | Agent 测试怎么覆盖三档？ | `AgentServiceTest` 27 个用例：两阶段工具循环、多次检索引用去重全局重编号、非检索工具无引用正常回答、检索无引用即使模型作答也拒答、非检索工具成功但模型给拒答文本仍拒答、未调工具直接作答拒答、缺 `[n]` 补来源、模型拒答但有引用走兜底摘要、`maxSteps` 未收敛兜底、最后一轮 content + tool_call、工具异常/未知工具/非法参数 JSON/无注册工具、输出截断、真实计算器与时间工具、topK 传递与显式覆盖、空问题/超长问题 400、LLM 首轮失败拒答、空响应拒答、`ensureCitationMarkers`/`buildCitationFallback`/`abbreviate` 单测、无 LLM 时 503、初始 prompt 含问题与 topK | ✅ |

### 13.5 部署 / 压测 / 验证口径

| # | 问题 | 答题要点 | 状态 |
|---|---|---|---|
| 21 | Docker 镜像怎么瘦身/分层？ | 三阶段：`frontend-build`（node:20-alpine + corepack/pnpm，构建 dist）→ `backend-build`（maven:3.9-eclipse-temurin-21，先 `dependency:go-offline` 缓存依赖层，再 `mvn -B -ntp -DskipTests package`）→ `runtime`（eclipse-temurin:21-jre-alpine，只拷 jar + dist）；构建工具不进运行镜像；`-DskipTests` 提速（测试由 CI 负责）；`.dockerignore` 排除 node_modules/target/dist/docs 等；非 root `app` 用户、`-XX:MaxRAMPercentage=75.0`、`HEALTHCHECK` wget `/health`；`DOCKER_NODE_IMAGE`/`DOCKER_MAVEN_IMAGE`/`DOCKER_JRE_IMAGE`/`NPM_REGISTRY`/`MAVEN_MIRROR_URL` 可覆盖基础镜像与源（Docker Hub 直连超时场景）；未用 BuildKit 缓存挂载/多架构构建 | ✅ |
| 22 | CI 怎么设计？ | GitHub Actions 三个 job：`backend`（ubuntu-latest，Temurin 21 + Maven 缓存，`mvn -B -ntp -f backend/pom.xml test`，Testcontainers 在 ubuntu-latest 可用；失败上传 surefire 报告）；`frontend`（Node 20 + pnpm 10.30.3，frozen-lockfile + `pnpm build`）；`docker`（`docker build -f backend/Dockerfile -t grounded-kb-app:ci .`，needs 前两者，验证构建上下文与镜像可构建）；默认不跑真实模型评测（`-Deval.enabled=true`）与 OSS 冒烟（`-Doss.smoke=true`，需真实凭据）；`concurrency` 取消同分支旧运行。局限：未做镜像推送/部署、未做真机端到端验收（由演示脚本 v2 在部署环境验证） | ✅ |
| 23 | 本地存储与删除怎么保证一致？ | `StorageService` 抽象（store/open/delete），`app.storage.type=local|oss`；Docker/Compose 默认 `local`（`STORAGE_TYPE=local`、`STORAGE_LOCAL_PATH=/app/data/documents`），本地 key `yyyy/MM/dd/<uuid>.<ext>`，防路径穿越；`OSS_ENABLED=false` 时无需 OSS 凭据，OSS 仍可用；上传先存后插库、插库失败删文件；`DELETE /api/documents/{id}`：不存在 404，显式删 chunk + document（不依赖级联）+ 本地/OSS 文件（失败只 warn）+ bump 缓存版本；与并发解析竞态为尽力而为（异步失败只记日志，不复活文档）；**前端无删除按钮**，只有后端 API | ✅ |
| 24 | 压测怎么做的？ | `scripts/loadtest.py`：纯 Python 标准库（无需 pip 安装）；支持 `search`/`chat` 模式、并发/总请求数、topK、`--spoof-ip` 随机 `X-Forwarded-For` 规避限流、`--rate-limit-test --chat-limit 20` 校验 429 + `Retry-After`、`--output` 落盘 JSON+Markdown 摘要；chat 模式会真实调用模型、消耗额度；输出含延迟分位/错误码/缓存与限流计数等，具体参数以 `python scripts/loadtest.py --help` 为准；**本文档不写具体 QPS 数字**，需在目标环境实测后标注环境再填 | ✅ |
| 25 | 测试和评测现状？ | `mvn test`：46 个测试类 / 346 用例 / 0 失败 / 0 错误 / 3 跳过（`EvaluationTest`、`OssFileStorageSmokeTest`×2；精确总数见 `VERIFICATION.md`）；新增覆盖多轮、缓存、Agent、限流、本地存储、删除、TraceId、整栈（Redis + PostgreSQL，Testcontainers）；评测仍是 **25 题旧结果**（Recall@5 1.0、MRR@10 A 0.925 / B 0.910 / C 0.975、引用准确率 88.9%、拒答 25/25、P95 约 12.8s），P0–P3 合入后**未重跑**，也**未做** RAGAS/LLM-judge；Docker 镜像构建/Compose 启动/真机问答的端到端验收以部署环境按 `DEMO.md` 演示脚本 v2 执行并记录为准 | ✅（边界如实说） |
