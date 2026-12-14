# 简历项目描述（草稿）

> 用法：面试前把数字换成最新一次真实运行结果；**不确定的数字宁可不写**。
> 配套：[ARCHITECTURE](ARCHITECTURE.md) 架构图 · [DEMO](DEMO.md) 演示脚本（含「演示脚本 v2」） · [INTERVIEW](INTERVIEW.md) 高频问题。
> 口径说明：后端 `mvn test` 全量 **46 个测试类 / 346 用例 / 0 失败 / 0 错误 / 3 跳过**（跳过项为真实模型评测 `EvaluationTest` 与需真实 OSS 凭据的 `OssFileStorageSmokeTest`×2；Agent 拒答规则更新后新增用例，精确总数以 `VERIFICATION.md` 为准）；评测数据仍为 **25 题旧评测**（P0–P3 合入后未重跑）；**未实现** RAGAS / LLM-as-judge；**未写** QPS 等压测数字（`scripts/loadtest.py` 仅提供压测能力，具体数值需在目标环境实测后填写并标注环境）。

## 一句话版

基于 Spring Boot 3.5 + Java 21 + PostgreSQL/pgvector + Redis + Vue 3 的文档检索增强问答（RAG）平台：文档上传 → 解析 → 切块 → 向量化 → 向量 + BM25 混合召回 → Rerank → 带引用的流式多轮问答；支持 Query Rewrite、Redis 答案缓存、轻量工具调用 Agent、TraceId 全链路与 Prometheus 指标、本地/OSS 双存储、Docker 多阶段镜像 + Compose 一键启动与 GitHub Actions CI，并配套自建评测流水线与可复现的工程化测试。

## 简历 3~5 行版

- 独立设计并实现 RAG 知识库问答平台（Java 21 / Spring Boot 3.5 / MyBatis-Plus / PostgreSQL + pgvector / Redis / 阿里云 OSS 或本地存储 / Vue 3 + Vite），前后端、部署与评测链路完整可演示；
- 设计「上传 → 解析 → 切块 → 向量化 → 检索 → 问答」异步管道与文档状态机（CAS 抢占、独立失败事务、启动恢复），支持失败重试、并发去重与文档删除（DB + 存储 + 缓存版本联动）；
- 实现向量召回 + 应用层 BM25（CJK 单字 + 相邻二元组）+ RRF 融合 + 模型 Rerank 的混合检索，配合两条拒答路径与 `[n]` 引用溯源；
- 设计多轮会话（PostgreSQL 持久化 + 摘要压缩 + 最近消息保留）与 Query Rewrite（追问改写为独立问题，失败回退原问题）；实现 Redis 答案缓存（键含问题 + 历史 + topK、版本号 `INCR` 失效、TTL 3600s/60s、Redis 异常自动降级为 NoOp），命中缓存不调用 Embedding/Rerank/LLM；
- 实现轻量 ReAct 风格工具调用 Agent（`knowledge_search` / `calculator` / `current_time`，`maxSteps=4`，引用按 chunkId 去重并全局重编号；拒答三档：有引用正常回答、无引用但非检索工具成功且有有效最终文本正常回答、其余固定拒答；不写会话、不流式，作为核心问答之外的可选增强）；
- 工程化：346 个自动化测试（46 个测试类，Testcontainers pgvector/Redis、DashScope 客户端 HttpServer 桩、SSE 断连/线程池拒绝/缓存/限流/整栈用例）；Redis Lua ZSET 滑动窗口限流 + 内存回退（429 带 `Retry-After`）；`X-Trace-Id` 透传 + Micrometer 5 个业务指标 + `/actuator/prometheus`；多阶段 Dockerfile（非 root、依赖层缓存、HEALTHCHECK）+ Compose 三服务一键启动 + GitHub Actions CI + 纯标准库压测脚本；
- 自建 25 题评测集与可复现评测流水线，输出三组策略对比与引用错误明细；MRR@10 从 0.910（混合召回）提升到 0.975（+Rerank），引用准确率 88.9%（口径见文档；该组数字为 P0–P3 之前运行，新功能合入后尚未重跑）。

## 60 秒自述

> 这个项目解决「团队文档散了搜不到、直接问大模型会瞎编」：我做了一个文档知识库，上传 PDF/Word/Markdown 后自动解析切块、向量化，
> 提问时先用「向量 + BM25」召回并用模型 Rerank，再让大模型只依据检索到的片段回答，答案带 `[n]` 引用、点开能看原文，资料里没有就明确拒答。
> 后来在核心链路上又补了多轮会话和追问改写：历史存 PostgreSQL，超过阈值把较早消息压成摘要、保留最近几条原文，追问先改写成独立问题再检索；
> 重复问题用 Redis 缓存（键带历史上下文和 topK，语料变更用版本号 `INCR` 整体失效，Redis 挂了自动降级），命中后不调检索和模型。
> 另外做了一个可选的轻量 Agent，让模型自己决定调「知识检索 / 计算器 / 当前时间」工具，最多 4 步，引用去重后全局重编号、没有检索依据仍然拒答；
> 工程上还有 TraceId + Prometheus 指标、Redis 滑窗限流 + 内存回退、Docker 多阶段镜像与 Compose 一键启动、GitHub Actions CI 和压测脚本。
> 技术栈是 Java 21、Spring Boot、pgvector、Redis、Vue 3。

## 可演示清单（面试现场/视频）

1. `docker compose up -d --build` 一键起 PostgreSQL + Redis + 应用（或本地 `mvn spring-boot:run` + 前端 `pnpm build`），浏览器打开 `http://localhost:8080`；
2. 上传 `samples/product-guide.md` → 状态流转 `UPLOADED → PARSING → CHUNKED → EMBEDDED`，查看切块；
3. 单轮提问可回答问题 → 流式回答 + `[n]` 引用面板（点开原文）；无关问题 → 明确拒答；
4. 多轮追问（如「那它支持私有化部署吗？」）→ 展示 `rewrittenQuery` 与「改写」标记，引用仍可核对；
5. 重复提问同一问题 → `cached=true`（答案缓存命中）；
6. Agent 模式切换 → 提问需要检索 + 计算/时间的问题 → 展示 `steps`（工具调用链）与引用；只问计算/时间时 `refused=false` 且 `citations=[]`，只问知识库无依据问题时 `refused=true` 固定拒答；
7. 删除文档（`DELETE /api/documents/{id}`，当前仅后端 API，无前端删除按钮）→ 列表消失，旧答案缓存因版本 bump 失效；
8. 可观测：`/actuator/prometheus` 看 `kb_qa_*` 指标、响应头 `X-Trace-Id` 对照日志；
9. 评测页三策略对比表（Recall / MRR / 引用准确率 / 拒答 / P95，旧评测结果）；
10. `mvn test`：46 个测试类 / 346 用例（3 个用例默认跳过，精确总数见 `VERIFICATION.md`）；`python scripts/loadtest.py --help` 查看压测参数。

## 不要写（避免被追问露馅）

- 不写用户量、QPS、线上准确率等无法验证的数字；压测脚本能跑，但**没有**在目标环境实测前不要写「QPS 达到 xxx」；
- 不写 RAGAS / LLM-as-judge / 生成质量自动评测（未实现，只有 25 题离线检索评测）；
- 不写分布式防击穿锁 / 缓存预热 / 布隆过滤器（未实现，`lock-ttl-ms`/`lock-wait-ms` 只是预留配置）；
- 不写「Agent 支持多轮 / 流式 / 步骤持久化」（未实现）或「Agent 是核心问答路径」（它是可选增强，核心仍是 `/api/chat`）；也不写「Agent 无引用一律拒答」（实际是三档：有知识库引用 / 非检索工具成功 / 其余拒答）；
- 不写「已通过 Docker 端到端验收 / 已上线」（Docker 镜像构建与 Compose 启动方式已具备，端到端验收以部署环境实测记录为准）；
- 不写「删除有前端按钮」（只有后端删除 API）；不写「多实例 Redis 限流已生产验证」（已实现 Redis 滑窗 + 内存回退，但只在集成测试/整栈测试中验证）；
- 不写微服务、消息队列、Milvus（本项目未使用），可以写「为什么这个规模不需要」；Redis 已用于**答案缓存 + 限流**，不要再说「没用 Redis」；
- 引用准确率等指标要带口径（小语料、单次运行、关键词判定、P0–P3 之前的结果），主动说明局限；
- 多轮会话之外，OpenAPI / 登录鉴权 / 多租户 / 评测重跑 / 前端删除 UI 仍未做，别说做了。
