# 面试高频问题与答题准备

> 用途：把「面试官会问什么」提前落成清单，每完成一个 Day 就补对应答案和数据。
> 图例：✅ 现在就能如实回答；⏳ 等后续补齐；❌ 还没做（**不要吹**）。
> 原则：只说真做过的；所有数字必须来自真实运行；每个答案尽量带「为什么 / 取舍 / 踩过的坑」。

## 0. 30 秒项目自述（背熟）

> 知源知识库是一个文档检索增强问答（RAG）平台：用户上传 PDF/Word/Markdown/TXT，系统解析、切块、向量化，
> 用「向量 + BM25 混合召回 + Rerank」找依据，再让大模型带 `[n]` 引用回答；检索不到时明确拒答。
> 我重点做了三件事：① 上传→解析→切块的异步管道与状态机，保证并发安全和失败可重试；
> ② 混合召回、Rerank 与引用溯源的问答链路；③ 自建评测集和可复现的评测流水线（25 题、三组策略对比、引用错误可定位）。
> 技术栈：Java 21、Spring Boot 3.5、MyBatis-Plus、PostgreSQL + pgvector、Flyway、阿里云 OSS、DashScope、Testcontainers、Vue 3 + Vite。
> 工程现状：后端 133 个测试（130 通过 + 3 默认跳过），前端三页已联调。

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
| 5 | 为什么用 Flyway？ | 表结构版本化、Testcontainers 每次自动建表；改结构加 V5 而不是改历史脚本（V1 建表、V2 列改名、V3 加 embedded_at+HNSW、V4 删 qa_session） | ✅ |
| 6 | Redis 用在哪？ | 当前限流是**单机内存滑动窗口**（IP+接口分组），未引入 Redis；多实例部署再换 Redis 计数 | ✅ |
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
| 6 | 文件存 OSS、元数据存 DB，一致性怎么保证？ | 先 OSS 后插库，插库失败删除 OSS 对象（`deleteQuietly`）避免孤儿 | ✅ |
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
| 7 | 文档更新/删除后向量怎么同步？ | 重试接口先删旧 chunk 再重算；删除 OSS 对象+DB 记录（当前无级联删除接口，属遗留） | ✅ |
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
| 15 | 多轮对话怎么处理？ | 未实现（V4 已删除未使用的 `qa_session` 预留表）；思路：保留最近 N 轮 + query 改写补全指代 | ❌ |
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
| 2 | token 成本怎么算、怎么省？ | 控制 top-k 与块大小、复用 embedding、高频问题缓存（未做）；`token_count` 是估算值 | ✅ |
| 3 | 限流做了吗？ | 单机内存滑动窗口，按 IP+接口分组（默认 120/min，问答 20/min），超限 429 + `Retry-After`；多实例需 Redis | ✅ |
| 4 | 服务重启 PARSING 怎么办？ | 启动恢复置 FAILED + 可重试；无运行时定时扫描（遗留） | ✅ |
| 5 | 日志/监控/告警？ | 结构化关键日志（id/key/阶段耗时）；Actuator 已关闭 `show-details`；无完整 APM | ✅ |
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

1. 不要吹没做的功能：多轮会话、删除 API、Dockerfile/CI/OpenAPI、Redis 限流都没做。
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

## 11. 代码审查加固记录（面试可当「工程质量」讲）

一次外部代码审查后按 P1/P2 修复（全部真实提交）：

- **P1 限流器内存**：key 永不删除 → 每 64 次请求全量清扫 + 活跃 key 上限 1 万、按最近活跃淘汰；
- **P1 SSE 线程模型**：core4/max8/queue50 + CallerRuns 会占 Tomcat 线程 → 改 core8/max16/queue200 + `AbortPolicy` 快速失败；客户端断开置 `clientGone` 停止消费 LLM 流（避免继续计费）；
- **P1 N+1 / 全表扫描**：文档列表 chunk 数 `GROUP BY` 批量查、summary 改库内聚合、分页 SQL 参数化；
- **P1 Rerank 降级拒答**：原来只有 Rerank 生效才判阈值 → 降级时用向量分 < `min-vector-score` 兜底；
- **P1 延迟**：向量召回与 BM25 并行（`retrievalExecutor`），日志加 `embedMs/recallMs/fusionMs/retrieveMs/llmMs`；
- **P1 配置脱敏**：默认值从个人工作空间域名改为公共 DashScope 端点，工作空间用环境变量覆盖；`enabled` 开关风格统一；
- **P2**：上传文件头校验、评测报告接口 classpath 回退、删死表（V4 drop qa_session）、删死代码、`token_count` 标注为估算；
- **未做/遗留**：Dockerfile、CI、OpenAPI、Redis 限流、完整 SPA fallback（无路由所以暂不需要）、多轮会话。

## 12. 评测可信度怎么看（面试话术）

> 这组数字目前只能当「策略横向对比」，不能当能力证明：

1. 语料只有 6 篇 / 约 40 个 chunk，Recall@5 已饱和为 1.0，只有 MRR 有区分度；
2. 相关性判定 =「文档名相等 + 内容含任一标准关键词」，粒度粗，存在口径误伤（报告里已记录 Q17）；
3. 单次运行、无重复取均值，Rerank/LLM 有随机性（temperature 0.2），0.015 的 MRR 差异可能是噪声；
4. 引用准确率 88.9% 的分母只有 27 条引用。

**它最大的价值不是数字，而是「有一套能自动跑、能复现、能定位引用错误的评测流水线」**——面试时这样讲比只报数字安全。
