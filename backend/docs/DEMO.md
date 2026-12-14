# 知源知识库：最终形态与演示脚本

> 本文回答三个问题：**做出来是什么样**、**演示时讲什么**、**每天做的事怎么拼进最终效果**。
> 每天开工前先看第 4 节，确认今天在链路里的位置和完成标志。

## 1. 一句话定义

**知源知识库（Grounded KB）** 是一个面向文档的检索增强问答（RAG）平台：把 PDF / Word / Markdown / TXT 文档变成可检索的知识库，支持带引用溯源的自然语言问答，并且用自己构造的评测集证明检索质量。

关键不是“接一个 LLM 接口”，而是把这条链路做完整、可解释、可评测：

```text
文档上传 → 解析/清洗 → Chunk → Embedding → 向量库
→ 向量 + BM25 混合召回 → Rerank → LLM 回答（带引用）
→ 评测集与指标
```

## 2. 最终形态（Day 10 时用户/面试官看到的东西）

### 2.1 能力清单

| 能力 | 用户看到什么 | 技术实现 | 对应 Day |
|---|---|---|---|
| 文档上传 | 拖拽/选择文件，20MB 内 pdf/docx/txt/md，非法文件有明确错误提示 | multipart 上传、类型/大小/路径穿越校验、UUID 落盘 | Day 1 |
| 解析与切块 | 文档列表状态自动变化：`UPLOADED → PARSING → CHUNKED`，显示块数；失败显示原因 | PDFBox / POI / 纯文本解析、按标题段落切块（带重叠）、chunk 入库 | Day 2 |
| 向量化 | 文档状态到 `EMBEDDED`，块数/维度可见 | DashScope `qwen3.7-text-embedding`（1024 维）+ pgvector 索引 | Day 3 |
| 混合召回 | 问答时的“检索证据”面板：向量 top-k、BM25 top-k、融合排序与分数 | pgvector 余弦检索 + PostgreSQL 全文/BM25 式检索 + 融合 | Day 4 |
| 带引用回答 | 答案流式输出，带 `[1][2]` 引用角标，点击展开原文片段 | Rerank + 引用构造 + SSE 流式 + LLM | Day 5 |
| 拒答 | 问知识库没有的内容，明确回答“未找到相关内容”并给出相关度 | 相关度阈值 + 引用校验 | Day 5 |
| 评测 | 评测页表格：Recall@5、MRR、引用准确率、P95 延迟，三组策略对比 | 自建评测集（问题→标准答案/相关文档），指标计算 | Day 6 |
| 可靠性 | 限流、异常兜底、任务状态可查、失败可重试 | 限流器、统一异常、状态机、重试接口 | Day 7 |
| 页面 | 文档管理页 + 知识库问答页 + 评测页 | Vue 3 最简前端（或 Spring Boot 托管静态页） | Day 8 |

### 2.2 三个页面

**① 文档管理页**
- 上传区（拖拽 + 选择文件）、上传进度/结果提示
- 文档列表：原始文件名、类型、大小、状态徽标、chunk 数、上传时间、错误原因（失败时）、重新解析按钮
- 状态含义可见：UPLOADED（已上传）→ PARSING（解析中）→ CHUNKED（已切块）→ EMBEDDED（已向量化）/ FAILED（失败）

**② 知识库问答页**
- 对话区：流式逐字输出；答案中的 `[1]`、`[2]` 可点击
- 引用来源卡片：文档名、页码/标题、chunk 原文片段（可展开全文）
- 引用来源侧栏：答案中的 `[n]` 与右侧引用卡片一一对应，点击可高亮定位；卡片展示文档名、标题与 chunk 原文
- 无答案场景：明确拒答 + 展示最相关的低分证据，而不是编造

**③ 评测页**
- 评测集信息：问题数、标注方式
- 指标卡：Recall@5、Recall@10、MRR、引用准确率、拒答正确率、P95 延迟
- 对比表：纯向量 / 向量+BM25 / 向量+BM25+Rerank 三组，说明每一步优化带来的收益

### 2.3 工程形态

- 一键启动：`docker compose up -d` + `mvn spring-boot:run`，浏览器打开一个地址即可演示
- 测试：`mvn test` 全绿（单元测试 + Testcontainers 真实 PostgreSQL/pgvector 集成测试），覆盖上传、解析、切块、检索、引用、拒答
- 文档：README 有架构图、链路说明、指标表和演示步骤；`docs/DEMO.md`（本文）+ 评测集 + 样例文档都在仓库里，可复现

## 3. 5 分钟演示脚本（面试/答辩用）

### Step 0：准备（1 分钟，提前做好）

- `docker compose up -d`，确认 PostgreSQL healthy
- 构建前端：`cd ../frontend && pnpm install && pnpm build`（演示时后端直接托管 `frontend/dist/`，浏览器打开 http://localhost:8080/ 即可）
- 样例文档在 `samples/`：3 篇知识文档（product-guide / architecture / evaluation）+ 3 篇干扰文档（legacy-v0 / competitor-note / team-meeting）
- 评测集 `eval/questions.jsonl`：25 条（20 条可回答 + 5 条应拒答），评测报告在 `eval/report.md` 与 `eval/report.json`

### Step 1：上传与解析（1 分钟）

> “先上传三份文档，系统会依次解析、切块、向量化。”

- 上传 3 份文档 → 列表里状态变化：`UPLOADED → PARSING → CHUNKED → EMBEDDED`
- 展示：每篇文档被切成多少块、解析失败时会有 `error_message`
- 讲解点：为什么按标题/段落切、块大小与重叠怎么选、切坏了会有什么后果（检索命中但答案缺上下文）

### Step 2：问答与引用（1.5 分钟）

> “问一个需要跨段信息的问题：部署这台服务需要哪些环境变量和端口？”

- 流式输出答案，答案末尾/句中有 `[1][2]`
- 点引用：展示来源文档、chunk 原文
- 讲解点：Embedding 召回 → BM25 召回 → RRF 融合 → Rerank → 拼 prompt → 引用编号与来源 chunk 一一对应

### Step 3：引用核对（0.5 分钟）

> “如果质疑答案，可以逐条核对它引用的是哪段原文。”

- 点击答案中的 `[n]`：右侧引用卡片高亮并滚动到对应来源
- 讲解点：引用编号与 chunk 一一绑定、LLM 只允许引用传入的候选块；BM25 命中关键词、向量召回语义相近段落、Rerank 精排减少「相关但答不上」的片段

### Step 4：拒答（0.5 分钟）

> “问一个知识库里没有的问题：公司年会在哪里办？”

- 预期：明确回答“知识库中未找到相关内容”，列出最低相关度，不编造
- 讲解点：RAG 的可靠性和“幻觉”治理，阈值是怎么定的（用评测集调）

### Step 5：评测对比（1 分钟）

> “最后看指标：同样 25 个问题，三种检索策略对比。”

- 表格：纯向量 / +BM25 / +Rerank 的 Recall@5、MRR、引用准确率、P95 延迟
- 讲解点：数字来自真实运行，不编造；为什么 Recall 提升但延迟增加、如何取舍

### Step 6：工程与总结（0.5 分钟）

- `mvn test` 全绿：测试覆盖上传、解析、检索、引用、拒答
- 架构图（`docs/ARCHITECTURE.md`）：单服务、PostgreSQL + pgvector、MyBatis-Plus、Flyway
- 明确的边界：不做登录/多租户/超大规模，Day 10 复盘“如果继续做会怎么演进”

## 4. 链路 × 每天贡献 × 完成标志

| Day | 做什么 | 完成标志（可验收） | 演示里体现 |
|---|---|---|---|
| Day 1 ✅ | 上传接口 + 三张基础表 | 上传成功落 OSS 并入库，`mvn test` 绿 | 上传动作 |
| Day 2 ✅ | 解析（PDF/DOCX/TXT/MD）与切块 | 状态变 CHUNKED，chunk 表有记录，内容可读，测试通过 | 状态流转、块数 |
| Day 3 ✅ | Embedding + pgvector 索引 | 状态变 EMBEDDED，向量写入并可做相似度检索 | 向量检索结果 |
| Day 4 ✅ | 向量 + BM25 混合召回（RRF） | 给定问题能返回融合后的 top-k、两路名次与分数 | 检索证据面板 |
| Day 5 ✅ | Rerank + 引用溯源 + SSE 问答 + 拒答 | 问答带 `[n]` 引用、可展开原文；无关问题拒答 | 问答与引用 |
| Day 6 ✅ | 评测集与指标 | 25 条评测集 + Recall@5/MRR/引用准确率/拒答正确率/P95 三组对比真实数字（`eval/report.md`） | 指标表格 |
| Day 7 ✅ | 限流、异常兜底、任务状态 | 429 有 `Retry-After`、异常统一提示、失败可重试、重启中断可恢复 | 稳定性 |
| Day 8 ✅ | Vue 3 + Vite 前端（文档管理 / 知识问答 / 评测报告） | 浏览器端完成上传、问答、引用核对、评测；`pnpm build` 后由后端单端口托管 | 全部页面 |
| Day 9 ✅ | README/架构图/简历描述/面试防守 | `docs/ARCHITECTURE.md`、`docs/RESUME.md`、`docs/INTERVIEW.md` 完成，README 文档索引完整 | 讲解稿 |
| Day 10 ✅ | 缓冲、演示、复盘 | 5 分钟演示彩排一遍过、记录问题与改进项（见第 10 节） | 完整演示 |

## 5. 评测指标定义（Day 6 实现）

- **Recall@k**：标准相关 chunk 中，被 top-k 召回的比例。`Recall@k = |召回的相关chunk ∩ top-k| / |标准相关chunk|`
- **MRR**：第一个相关 chunk 的排名倒数均值。`MRR = mean(1 / rank_first_relevant)`
- **引用准确率**：答案中标注的引用 `[n]`，其来源 chunk 确实与标准答案相关的比例
- **拒答正确率**：评测集中“应拒答”的问题里，正确拒答的比例
- **P95 延迟**：一次问答端到端耗时的 P95（检索 + Rerank + LLM 首包/完整）

三组策略对比：`纯向量`、`向量+BM25(RRF)`、`向量+BM25+Rerank`，用同一评测集、同一 top-k 设置跑，输出表格。

## 6. 演示数据与评测集（Day 6 前准备）

- `samples/`：3 份可公开的样例文档（从本仓库文档派生即可，不含任何密钥/隐私）
- `eval/questions.jsonl`：每行一条，字段：
  ```json
  {"id": "q01", "question": "部署服务需要哪些环境变量？", "answer_keywords": ["DB_URL", "DB_USER", "DB_PASSWORD"], "relevant_doc": "部署手册.docx", "should_refuse": false}
  ```

## 7. 面试防守（对应归档的 Day 0-1 交接文档 `docs/archive/HANDOFF-day0-1.md` 第 1 节）

- **为什么这样切 Chunk？** 目标块大小、重叠、按语义边界切的原因；切太碎的召回噪声、切太大的上下文稀释；用评测集验证块大小选择
- **为什么向量召回不够？** 专有名词/型号/编号类问题 BM25 更稳；向量对同义表达更好；混合召回 + RRF 融合的收益有数据
- **Rerank 解决什么？** 召回的粗排有噪声，交叉编码器精排提高引用准确性；代价是延迟
- **引用溯源怎么实现？** chunk 与引用编号一一绑定，答案生成时只允许引用传入的 chunk 编号，前端展示来源与原文
- **检索不到怎么拒绝回答？** 相关度阈值 + LLM 指令约束 + “无引用不回答”策略，用评测集调阈值
- **优化前后指标多少？** Recall@5、MRR、P95 的具体数字，来自自己的评测集

## 8. 范围外（明确不做）

- 不做登录/鉴权/多租户；不接第三方复杂权限模型
- 不拆微服务，不接 Nacos/网关/消息队列
- 不做大规模数据（目标：几十~几百份文档的可复现演示）
- 不虚构用户量、QPS、准确率；所有指标来自真实运行

## 9. 进度看板

与 README「当前进度」保持一致；完成一个 Day 就勾掉一个，并在本文第 4 节记录完成标志。

- [x] Day 1：文档上传、元数据表结构
- [x] Day 2：文档解析与 Chunk
- [x] Day 3：Embedding 与向量索引
- [x] Day 4：向量 + BM25 混合召回（RRF 融合）
- [x] Day 5：Rerank、引用溯源、SSE 问答与拒答
- [x] Day 6：评测集与指标（25 条、三组策略对比）
- [x] Day 7：限流、异常兜底、任务状态（429 + Retry-After、统一异常、启动恢复）
- [x] Day 8：Vue 3 + Vite 前端（文档管理 / 问答 / 评测）与后端托管
- [x] Day 9：架构图、简历描述、面试清单与演示准备材料（`docs/ARCHITECTURE.md`、`docs/RESUME.md`）
- [x] Day 10：演示彩排与复盘（2026-12-11 完成，记录见第 10 节）

## 10. 演示彩排记录（Day 10）

- 日期：2026-12-11；环境：Docker Desktop（`pgvector/pgvector:pg17`）、前端 `dist` 由后端 8080 单端口托管
- 彩排结果（真实执行，证据在 `backend/target/e2e/day10/`）：
  - `GET /` → 200（前端首页）、`/assets/index-*.js|css` → 200、`/health` → UP
  - 上传 `samples/product-guide.md` → 文档 id=7，约 1s 内到 `EMBEDDED`
  - 同步问答 → 200，9.6s，`refused=false`，答案 2403 字符
  - SSE 流式问答 → 200，7.3s，`meta` ×1、`token` ×24、`done` ×1（逐字效果正常）
  - 无关问题 → 200，0.5s，`refused=true`（未调用 LLM，直接拒答）
  - `GET /api/evaluation/report` → 200（25 题、6 篇文档、引用准确率 88.9%、P95 12800ms）
- 已发现的小问题：同步问答约 9.6s（LLM 生成为主），演示时优先用 SSE 展示流式效果；演示结束记得停后端与 Docker
- 复盘改进项（如果继续做）：多轮会话、评测语料扩充（当前 Recall 饱和）、Redis 分布式限流、Dockerfile/CI

## 11. 演示脚本 v2（P0–P3）

> 适用版本：P0–P3 完成态（2026-12-14）。新增 Docker 一键启动、多轮会话与 Query Rewrite、Redis 答案缓存、轻量 Agent、TraceId + 指标、Redis 滑动窗口限流、本地存储、文档删除、压测脚本；§1–§10 的单轮演示仍然有效。
>
> 说明：本节给出**操作与预期现象**，实际端到端 Docker 验收结果以 lead 的验证记录为准，本文不预先声称「已通过 Docker 端到端验证」。所有 `curl` 示例按 bash / Git Bash / WSL 书写（PowerShell 见 11.1 小贴士）；依赖真实 `DASHSCOPE_API_KEY` 与可用模型；默认端口 `APP_PORT=8080`，改成 `18080` 时请替换下文所有 `8080`。评测数据仍为 Day 6 的 25 题旧结果（`backend/eval/report.*`），P0–P3 后尚未重跑；RAGAS / LLM-as-judge、防击穿锁未实现（见根 README「已知限制」）。

### 11.0 步骤总览

| 步骤 | 操作 | 重点看什么 |
| --- | --- | --- |
| 11.1 | `docker compose up -d --build` | 三容器健康、`/health`、`/actuator/health`、首页 200 |
| 11.2 | 上传 3 个 `samples/*.md` 并等待 `EMBEDDED` | 上传响应 `id`、状态流转、切片查询 |
| 11.3 | 单轮问答（同步 / SSE） | `citations`、`conversationId`、`X-Trace-Id`、`refused=false` |
| 11.4 | 同会话追问 + `GET /api/conversations/{id}` | `rewrittenQuery` 非空、历史 4 条、`summary` 未触发 |
| 11.5 | 两次独立提问同一问题 | 第二次 `cached=true`、耗时下降、仍写会话 |
| 11.6 | 连发触发 `/api/chat` 限流（可选） | 第 21 次 429 + `Retry-After` + `X-Trace-Id` |
| 11.7 | Agent 四连问（知识库 / 计算 / 时间 / 库外问题） | `steps`、引用去重、三档拒答、`refused`/`citations` |
| 11.8 | `DELETE /api/documents/{id}` | 404、切片/文件/缓存版本失效、前端无删除按钮 |
| 11.9 | TraceId / 日志 / `/actuator/prometheus` | `X-Trace-Id` 透传、指标 `kb_*`、三档拒答的指标 |
| 11.10 | `scripts/loadtest.py` | 汇总统计、`loadtest-report.{json,md}`、压测观察值口径 |
| 11.11 | `docker compose down` | 保留数据卷；`down -v` 才清空数据 |

### 11.1 一键启动（Compose 三服务）

前提：Docker Desktop 已启动；仓库根目录的 `backend/.env` 已按 `backend/.env.example` 填写 `DASHSCOPE_API_KEY`（本地存储默认、无需 OSS 凭据）。compose 读取的是 `backend/.env`，不是仓库根目录的 `.env`。

```bash
cd backend
cp .env.example .env        # 首次：编辑 .env，填 DASHSCOPE_API_KEY=sk-xxx
docker compose up -d --build
docker compose ps
```

预期现象：

- 构建 `grounded-kb-app` 镜像（多阶段：前端 `pnpm build` → 后端 `mvn package` → 运行时 JRE 镜像）；首次构建需要拉取 `node:20-alpine`、`maven:3.9-eclipse-temurin-21`、`eclipse-temurin:21-jre-alpine`、`pgvector/pgvector:pg17`、`redis:7-alpine`。
- `docker compose ps` 看到 `grounded-kb-postgres`、`grounded-kb-redis`、`grounded-kb-app` 三个容器，`healthy`（app 有 60s `start-period`，首次启动耐心等 `healthy`；期间 `docker compose logs -f app` 看 Flyway 迁移和启动日志）。
- 这是 `name: grounded-kb` 项目：`docker compose logs app`、`docker compose down` 在 `backend/` 目录执行即可，不必带 `-p`。

```bash
curl -s http://localhost:8080/health              # 期望 {"status":"UP","service":"grounded-kb"}
curl -s http://localhost:8080/actuator/health     # 期望 {"status":"UP"}（show-details=never，不暴露组件细节）
curl -s -o /dev/null -w "%{http_code}\n" http://localhost:8080/   # 期望 200（前端首页由后端托管）
```

小贴士：

- **8080 被占用**：`$env:APP_PORT=18080; docker compose up -d --build`（PowerShell）或 `APP_PORT=18080 docker compose up -d --build`（bash），之后把本节所有 `8080` 换成 `18080`。端口由 `app.ports: "${APP_PORT:-8080}:8080"` 控制，容器内始终 8080。
- **Docker Hub 直连超时**：可在 `backend/.env` 或当前 shell 覆盖镜像/源变量（compose 会把它们作为 `build.args` 传给 Dockerfile）：`DOCKER_NODE_IMAGE`、`DOCKER_MAVEN_IMAGE`、`DOCKER_JRE_IMAGE`、`NPM_REGISTRY`、`MAVEN_MIRROR_URL`（例如 `DOCKER_NODE_IMAGE=docker.m.daocloud.io/library/node:20-alpine`），再 `docker compose build --no-cache app && docker compose up -d`。变量含义见 `backend/.env.example`。
- **PowerShell 发 JSON**：PowerShell 5.1 里 `curl` 是 `Invoke-WebRequest` 别名，且中文参数容易乱码；建议 POST 用 `Invoke-RestMethod`，GET/上传/删除用 `curl.exe`。示例：

  ```powershell
  $body = @{ question = '知源知识库支持哪些文件格式？'; topK = 5 } | ConvertTo-Json
  Invoke-RestMethod -Method Post -Uri http://localhost:8080/api/chat -ContentType 'application/json; charset=utf-8' -Body $body
  ```

- compose 中 `REDIS_ENABLED=true`（缓存、Redis 限流生效）、`STORAGE_TYPE=local`、`OSS_ENABLED=false` 已固定写入环境变量；`application.yml` 里的默认值（Redis 关、存储 OSS）只在本地 `mvn spring-boot:run` 时生效。

### 11.2 上传文档并等待可用（解析 / 向量化）

```bash
cd backend
curl -s -F "file=@samples/product-guide.md"  http://localhost:8080/api/documents
curl -s -F "file=@samples/architecture.md"   http://localhost:8080/api/documents
curl -s -F "file=@samples/evaluation.md"     http://localhost:8080/api/documents
```

预期现象：

- 每个上传返回 `{"code":200,"message":"success","data":{"id":1,"originalName":"product-guide.md","status":"UPLOADED"}}`（`id` 以实际返回为准，下文统一记为 `1`；如果库里已有文档请替换成你的实际 id）。
- 上传返回后**异步**解析 + 切块 + 向量化；轮询直到 `EMBEDDED`（通常数秒到几十秒，取决于模型响应，以实测为准）：

  ```bash
  curl -s http://localhost:8080/api/documents/1          # 看 data.status；目标是 "EMBEDDED"
  curl -s http://localhost:8080/api/documents            # 列表：data 中可见 3 篇文档
  curl -s "http://localhost:8080/api/documents/1/chunks?page=1&size=5"   # 看切片与 [n] 编号
  ```

- 若某篇 `status=FAILED`：`GET /api/documents/{id}` 看 `errorMessage`；修好后 `POST /api/documents/{id}/parse` 重解析（仅 `UPLOADED`/`FAILED` 可重解析，`CHUNKED`/`EMBEDDED` 返回 409）。
- 界面：文档管理页上传三个样例文件 → 状态徽标 `UPLOADED → CHUNKING → CHUNKED → EMBEDDING → EMBEDDED` → 点「查看切片」看分块与引用编号。演示时建议等 `EMBEDDED` 再问答，避免答不出。

### 11.3 单轮问答（带引用）

```bash
curl -s -i -X POST http://localhost:8080/api/chat \
  -H "Content-Type: application/json" \
  -d '{"question":"知源知识库支持哪些文件格式？","topK":5}'
```

预期现象（同步接口返回 `ApiResponse<ChatResponse>`）：

- HTTP 200；响应头带 `X-Trace-Id: <32 位 hex>`（未传请求头时自动生成）。
- `data.answer` 是基于知识库的回答，含 `[1]` 等引用标记；`data.refused=false`；`data.citations` 非空（每条含 `index`/`docId`/`documentName`/`chunkId`/`content`）；`data.latencyMs > 0`。
- `data.conversationId` 为字符串形式的新会话 id（记为 `<CID>`）；`data.rewrittenQuery` 为 `null`（无历史不触发改写）；`data.cached=false`。
- 会话消息已落库：`GET /api/conversations/<CID>` 返回该会话，`messages` 有 2 条（1 条 user + 1 条 assistant）。

SSE 流式（想看逐字效果时）：

```bash
curl -N -s -X POST http://localhost:8080/api/chat/stream \
  -H "Content-Type: application/json" \
  -d '{"question":"知源知识库支持哪些文件格式？","topK":5}'
```

预期：依次收到 `event:meta`（含 `conversationId`、`refused`、`citations`、`rewrittenQuery`、`cached`）、多个 `event:token`（`data` 为增量文本）、`event:done`（含 `answer`、`refused`、`citations`、`latencyMs`、`conversationId`、`rewrittenQuery`、`cached`）。`-N` 关闭缓冲才能看到逐字输出；出错时收到 `event:error`。

界面：问答页「多轮问答」模式 → 输入问题 → 流式回答 + 引用卡片（`[n]` 对应文档名/切片）。

### 11.4 多轮追问（Query Rewrite）

记下 11.3 返回的 `<CID>`，直接发一个省略主语的追问：

```bash
curl -s -X POST http://localhost:8080/api/chat \
  -H "Content-Type: application/json" \
  -d '{"question":"那单个文件大小上限是多少？","topK":5,"conversationId":"<CID>"}'
```

预期现象：

- `data.rewrittenQuery` 非 `null`，是结合历史改写后的独立问题（例如「知源知识库单个文件大小上限是多少？」，模型输出以实测为准）；改写只用于检索/生成，缓存键与会话消息仍用原问题。
- `data.conversationId` 仍为 `<CID>`；`data.cached=false`（缓存键含历史，追问不会命中 11.3 的缓存）；`data.refused=false`；`citations` 来自 `product-guide`（看 `documentName`）。
- `curl -s http://localhost:8080/api/conversations/<CID>`：`data.messages` 共 4 条（2 user + 2 assistant，按时间升序）；assistant 消息带 `citations`/`refused`/`cached`/`rewrittenQuery`；`data.summary=null`（未到 8 条阈值，不触发摘要）；`conversationId` 在此详情里按数字返回。
- 继续追问到该会话累计 8 条消息后，`summary` 会变为非空摘要、`summarizedUntil` 推进、只保留最近 4 条原文（`GET /api/conversations/<CID>` 的 `messages` 变短，`summary` 非空）。
- 回退行为：改写失败 / 改写结果为空 / 与原文相同 → `rewrittenQuery=null`，自动回退用原问题检索；`app.conversation.enabled=false` 时不会创建会话，`conversationId` 被忽略（`ChatService` 记 warn 后按单轮处理）。

界面：在同一页面继续追问（`localStorage` 保存的 `conversationId` 自动带上）→ 用户气泡上方出现「已结合上下文改写为：…」；刷新页面 → 按 `localStorage` 的 id 调 `GET /api/conversations/{id}` 回填历史（含引用、拒答、缓存、改写标记）；点「新会话」→ 清空当前会话视图并移除本地 `conversationId`，下一条问题由后端新建会话。

### 11.5 重复提问命中缓存（`cached=true`）

缓存键：`kb:answer:{version}:{sha256(question + "\n" + historyPrompt + "\n" + topK)}`，`version` 来自 `kb:cache:version`。**新会话的历史为空**（`historyPrompt=""`），所以「同一问题 + 同一 `topK` + 两次都新开会话」才命中；同一会话内紧接着重问不会命中（历史变了）。

```bash
# 连续两次都不带 conversationId：各自新建会话、历史都为空 → 命中同一缓存键
curl -s -X POST http://localhost:8080/api/chat -H "Content-Type: application/json" \
  -d '{"question":"切块的默认参数是什么？","topK":5}'
curl -s -X POST http://localhost:8080/api/chat -H "Content-Type: application/json" \
  -d '{"question":"切块的默认参数是什么？","topK":5}'
```

预期现象：

- 第 1 次：`cached=false`，真实走 Embedding → 混合检索 → Rerank → LLM；`conversationId` 为会话 A。
- 第 2 次：`cached=true`、`rewrittenQuery=null`、`latencyMs` 明显小于第 1 次（以实测为准），`citations` 与第 1 次一致；`conversationId` 为会话 B（与 A 不同）。
- 命中缓存不调 Embedding/Rerank/LLM，但**仍写会话消息**：`GET /api/conversations/{B}` 可见 assistant 消息 `cached=true`、原文 redis 缓存保留；`answer` 来自缓存。
- 缓存有效期：命中答案 3600s、拒答 60s（`app.cache.ttl-seconds` / `app.cache.negative-ttl-seconds`；compose 未覆盖）。拒答也缓存，所以库外问题第二次会很快返回 `refused=true, cached=true`。

看 Redis（compose 服务名 `redis`、容器名 `grounded-kb-redis`）：

```bash
docker exec -it grounded-kb-redis redis-cli --scan --pattern 'kb:answer:*'
docker exec -it grounded-kb-redis redis-cli get kb:cache:version    # 缓存版本号
docker exec -it grounded-kb-redis redis-cli ttl <上面某个 kb:answer:* 键>   # 约 3600s
```

界面：点「新会话」→ 问一个此前没问过的问题（如「切块的默认参数是什么？」）→ 再点「新会话」→ 原样再问一次 → 第二次回答旁显示「命中缓存」标记。

注意：

- 换 `topK`、换会话历史、缓存在 3600s 后过期，都不会命中；`REDIS_ENABLED=false` 时用 `NoOpAnswerCache`，永远 `cached=false`。
- 文档解析/向量化/重解析/删除成功或失败都会 `INCR kb:cache:version`，旧版本键不再命中（留在 Redis 里直到 TTL 过期）。
- `app.cache.lock-ttl-ms` / `lock-wait-ms` 只是预留配置：**未实现**分布式防击穿锁（见根 README「已知限制」）。

### 11.6 限流 429（可选；建议先等 60 秒）

默认 `app.rate-limit`：`chat-limit=20 次 / 60 秒`（路径前缀 `/api/chat`，含 `/api/chat/stream`）、`default-limit=120 次 / 60 秒`（其余 `/api/**`），按 IP（`X-Forwarded-For` 首个 IP 优先）计数。11.3–11.5 已经消耗了 chat 配额，**先等 60 秒让窗口滑过**（或直接在新环境只跑本节）。

```bash
for i in $(seq 1 21); do
  curl -s -o /dev/null -w "%{http_code}\n" -X POST http://localhost:8080/api/chat \
    -H "Content-Type: application/json" -d '{"question":"公司年会在哪里举办？"}'
done
# 期望：前 20 个 200，第 21 个 429（若前面步骤的请求仍在窗口内，429 会提前出现）

curl -i -X POST http://localhost:8080/api/chat -H "Content-Type: application/json" \
  -d '{"question":"公司年会在哪里举办？"}'
```

预期现象：

- 触发时返回 `HTTP/1.1 429`；响应头含 `Retry-After: <剩余秒数>` 与 `X-Trace-Id: <hex>`；响应体为统一 JSON：`{"code":429,"message":"请求过于频繁，请稍后再试","data":null}`。
- 日志有 warn：`触发限流 ip=..., path=/api/chat, group=chat, limit=20/60s`；指标 `kb_rate_limit_rejected_total{group="chat"}` +1；Redis 中可见 `kb:ratelimit:chat:*` 键（`redis-cli --scan --pattern 'kb:ratelimit:*'`）。
- 「公司年会在哪里举办？」取自评测集拒答题（`backend/eval/questions.jsonl` 的 id=25、`should_refuse=true`），首次走拒答、不调 LLM，随后 60s 内命中拒答缓存；循环不会产生 21 次模型调用。
- 窗口滑过 60 秒后恢复 200。Agent 的 `/api/agent/chat` 归 `default` 组（120 次/60 秒），不受 chat 的 20 次限制。

一键验证（可选）：`python scripts/loadtest.py --rate-limit-test --chat-limit 20` —— 脚本用**本次运行随机生成的 RFC 5737 测试 IP** 作为限流 key（`X-Forwarded-For`），连续请求 `/api/chat` 共 `chat-limit + 5` 次（默认 25 次；问题取 `backend/eval/questions.jsonl` 中第一道 `should_refuse=false` 的题并重复使用，首次真实问答、其余命中缓存，费用可控），断言前 20 次放行、后续返回 429 且带 `Retry-After`，并写 `scripts/loadtest-report.json` + `.md` 摘要。`--chat-limit` 必须与服务端 `RATE_LIMIT_CHAT_LIMIT`（默认 20）一致；它用测试 IP，不受 11.3–11.5 真实 IP 窗口影响（仅当两次运行间隔 < 60 秒且随机到同一测试 IP 时可能提前 429）。脚本退出码：0 通过、1 断言失败、2 参数错误。

界面：连续快速提问超过 20 次/分钟会看到限流错误提示（前端展示后端 `message`）；等窗口滑过再继续。

### 11.7 Agent 问答（`steps` / 工具调用 / 三档拒答）

接口：`POST /api/agent/chat`，请求 `{"question": "...", "topK": 5}`（`topK` 可省略，默认 `app.chat.top-k=5`，越界夹取 1~10）；响应 `data` 含 `answer`、`refused`、`citations`、`steps`（`step/tool/input/output`）、`latencyMs`。Agent 不写会话记录、不流式、不持久化步骤、不参与多轮。

**① 知识库问答（调用 `knowledge_search`）**

```bash
curl -s -X POST http://localhost:8080/api/agent/chat -H "Content-Type: application/json" \
  -d '{"question":"知源知识库支持哪些文件格式？","topK":5}'
```

预期：`data.refused=false`；`data.citations` 非空（按 `chunkId` 去重、按首次出现顺序全局重编号 1..n）；`data.answer` 含 `[n]`（模型未写 `[n]` 时自动补「引用来源：[1] 文档名；…」）；`data.steps` 至少 1 条 `knowledge_search`（`step` 从 1 递增、`tool="knowledge_search"`、`input` 为模型生成的 JSON 参数、`output` 为工具输出，超过 `app.agent.tool-output-max-chars=300` 截断并以 `…` 结尾）；`data.latencyMs`。

**② 计算器（调用 `calculator`）**

```bash
curl -s -X POST http://localhost:8080/api/agent/chat -H "Content-Type: application/json" \
  -d '{"question":"计算 (128 + 64) / 3"}'
```

预期：`data.steps` 含 `tool="calculator"`，`output` 为求值结果 `64`（整数不带小数点；表达式仅允许数字、小数点、`+ - * /`、括号与空白）；`data.citations=[]`；`data.refused=false`；`data.answer` 为模型基于工具结果给出的文本（如「(128 + 64) / 3 = 64」，以实测为准）。

**③ 当前时间（调用 `current_time`）**

```bash
curl -s -X POST http://localhost:8080/api/agent/chat -H "Content-Type: application/json" \
  -d '{"question":"现在几点了？"}'
```

预期：`data.steps` 含 `tool="current_time"`，`output` 形如 `2026-12-14 21:20:00`（固定按 Asia/Shanghai 时区、`yyyy-MM-dd HH:mm:ss`）；`data.citations=[]`；`data.refused=false`；`answer` 为模型给出的时间说明。

**④ 知识库外问题（拒答兜底）**

```bash
curl -s -X POST http://localhost:8080/api/agent/chat -H "Content-Type: application/json" \
  -d '{"question":"公司年会在哪里举办？"}'
```

预期：`data.refused=true`、`data.answer="知识库中未找到相关内容。"`、`data.citations=[]`（`steps` 可能为空——模型直接拒答，或有一次无引用的 `knowledge_search`）。三档判定以 `AgentService` 为准：

1. 收集到 `knowledge_search` 的非空 citations → `refused=false`，answer 用模型最终文本（缺 `[n]` 自动追加「引用来源：[1] 文档名；[2] 文档名」；模型只给拒答/空文本或达到 `max-steps` 仍未收敛 → 用引用片段摘要兜底，形如「根据知识库检索结果：\n[1] 文档名 · 标题：片段摘录（每条 ≤160 字）」）；
2. 无 citations，但 `calculator`/`current_time` 等非检索工具成功执行（输出不以「错误：」开头）且模型给出有效最终文本 → `refused=false`、`citations=[]`；
3. 其余（未调任何工具直接作答、`knowledge_search` 无引用、工具全部失败/参数非法、模型只给拒答/空文本、LLM 首轮失败）→ `refused=true`，answer 固定「知识库中未找到相关内容。」。知识库外问题（天气/量子纠缠）：`knowledge_search` 相关性门槛不达标 → 空 citations + note → 落本档拒答。

**模型兼容性**：需要支持 function calling（`tools`/`tool_calls`）的模型，如 `qwen3.7-flash`（**是否支持以实测为准**）。上游模型不支持 `tools` 返回 400 时，`AgentService` 会捕获异常并结束工具循环（日志 warn：`Agent 第 1 轮调用大模型失败，结束工具循环: ...`），响应表现为 `refused=true`、固定拒答文案、`steps=[]`（不会把 400 透传给调用方）；此时需在 `backend/.env` 的 `CHAT_MODEL` 或 `app.chat.model` 切换为支持工具调用的模型；当前无自动回退（Agent 不会退回纯文本问答）。`app.chat.enabled=false` 时 Agent 返回 503；`app.agent.enabled=false` 时 `/api/agent/chat` 404。

**约束**：Agent 调用不写 `chat_message`、不改变 `GET /api/conversations/{id}` 的内容；`steps` 仅随本次响应返回、不落库；循环上限 `app.agent.max-steps=4`（命中上限或模型不再调用工具即结束）。

界面：问答页切到「Agent 模式（工具调用）」→ 提问 → 答案下方显示工具步骤时间线（第 n 步 / 工具名 / 输入参数 / 输出，可展开），下方是引用卡片与「Agent 模式」标记；Agent 消息只保留在当前页面，刷新后不恢复（不落库）。

### 11.8 删除文档

```bash
curl -i -X DELETE http://localhost:8080/api/documents/1
```

预期现象：

- 返回 `200`，`{"code":200,"message":"success","data":null}`；`GET /api/documents/1` → 404；再次 `DELETE /api/documents/1` → 404（统一错误体 `{"code":404,"message":"文档不存在: 1","data":null}`）；列表里不再有该文档。
- 删除内容：`document_chunk` → `document` 行 → 本地/OSS 原件 → `INCR kb:cache:version` 使问答缓存失效。随后重问 11.5 的问题不会再 `cached=true`（旧键版本已失配）；`docker exec grounded-kb-app ls -R /app/data/documents` 可见对应文件已清理（以容器内实际为准）。
- 并发说明（`DocumentService.deleteDocument` 注释）：切块显式删除、不依赖数据库级联；若删除时异步解析仍在跑，解析侧后续的切块写入可能因外键约束失败、状态更新影响 0 行（均不报错，失败只落日志），不会把已删除的文档写回。演示时建议等 `EMBEDDED` 再删。
- **前端没有删除按钮**：删除只有后端 API，用 `curl` / Postman 演示。
- 若删的是 11.2 的文档 1，后续 11.5 的缓存样例数据随之失效；如需继续演示缓存，请重新上传文档。

### 11.9 可观测（TraceId / 指标 / 健康检查）

```bash
# 1) 自定义 traceId：合法请求头会被复用并回显；不合法则重新生成 32 位 hex
curl -s -D - -o /dev/null -H "X-Trace-Id: demo-trace-001" http://localhost:8080/api/documents
#    期望响应头含 X-Trace-Id: demo-trace-001（校验规则 ^[A-Za-z0-9._-]{1,64}$）
curl -s -D - -o /dev/null -H "X-Trace-Id: bad trace!" http://localhost:8080/api/documents | grep -i x-trace-id
#    期望返回新生成的 32 位 hex，而不是原值（空格/感叹号不合法）

# 2) 带 traceId 的问答 + 日志串联（用 11.3 的问题，可能命中缓存）
curl -s -X POST http://localhost:8080/api/chat -H "Content-Type: application/json" \
  -H "X-Trace-Id: demo-trace-001" -d '{"question":"知源知识库支持哪些文件格式？","topK":5}'
docker compose logs app | grep demo-trace-001
#    期望日志行形如：INFO [demo-trace-001] ... 问答完成（或 问答命中缓存）question=...（日志 pattern 带 [%X{traceId:-}]）

# 3) Prometheus 指标
curl -s http://localhost:8080/actuator/prometheus | grep -E '^kb_'
```

预期指标（Micrometer 点号名 → Prometheus 下划线名，Counter 带 `_total`；以实际导出为准）：

| 代码中的指标 | Prometheus 导出（约） | 触发方式 |
| --- | --- | --- |
| `kb.qa.requests`（tags：`mode`、`refused`、`cached`） | `kb_qa_requests_total{mode="sync",refused="false",cached="false"}` | 11.3 / 11.5 / 11.7 |
| `kb.qa.latency`（tag：`mode`，Timer） | `kb_qa_latency_seconds_count/_sum/_max{mode="sync"}` | 同上 |
| `kb.qa.cache`（tag：`result=hit|miss`） | `kb_qa_cache_total{result="hit"}` / `{result="miss"}` | 11.5 两次提问后各 +1 |
| `kb.agent.steps`（Summary） | `kb_agent_steps_count` / `_sum` | 11.7 每次 Agent 调用后 |
| `kb.rate_limit.rejected`（tag：`group`） | `kb_rate_limit_rejected_total{group="chat"}` | 11.6 触发 429 后 |

其他：

- Actuator 暴露 `health,info,metrics,prometheus`：`curl -s http://localhost:8080/actuator/health` → `{"status":"UP"}`；`curl -s http://localhost:8080/actuator/metrics/kb.qa.requests` 用点号查询；业务健康检查 `GET /health` 供容器 `HEALTHCHECK` 使用。
- TraceId：`TraceIdFilter` 最高优先级，管所有请求（含 429）；`RateLimitFilter` 在其后，所以 11.6 的 429 也带 `X-Trace-Id`；日志 pattern 通过 `logging.pattern.level: "%5p [%X{traceId:-}]"` 让每行带 `级别 [traceId]`，同一请求的日志可用 traceId 串起来。
- 未接入 APM/链路追踪后端、未做日志集中采集与告警、`/actuator/info` 未填充构建信息（见根 README「已知限制」）。

### 11.10 压测

```bash
# 检索接口压测（不调用模型，可放心加大并发/次数；--spoof-ip 规避限流）
python scripts/loadtest.py --mode search --concurrency 10 --total 100 --spoof-ip

# 问答接口压测（真实调用模型，按量计费；--spoof-ip 避免触发 /api/chat 20 次/分钟限流）
python scripts/loadtest.py --mode chat --concurrency 5 --total 20 --spoof-ip
```

预期现象：

- 先打印配置（`mode`、`base-url`、`concurrency`、`total`、`top-k`、`spoof-ip` 等），随后输出汇总：请求数/成功数/HTTP 状态码分布、错误率与错误样例、latency 的 min/avg/P50/P90/P95/P99/max、吞吐（QPS，字段 `throughput_rps`）、`refused` 数与平均引用数（chat 模式另含拒答率与平均服务端耗时；search 模式另含平均结果数与 top1 文档）。
- 结束写出报告：默认 `scripts/loadtest-report.json` + 同名 `.md` 摘要（`--output` 可改路径，`.md` 与 `.json` 同名）；报告含 `summary` 与逐请求 `requests`。问题默认读取 `backend/eval/questions.jsonl` 中 `should_refuse=false` 的题并轮转（`--questions-file` 可换；文件缺失时用内置兜底问题）。
- 退出码：压测模式恒为 0（统计结果看报告）；`--rate-limit-test` 通过为 0、失败为 1；参数错误为 2。详细参数以 `python scripts/loadtest.py --help` 为准（`--base-url` 默认 `http://127.0.0.1:8080`；compose 改端口时传 `--base-url http://127.0.0.1:18080`）。
- **口径**：报告里的 QPS、P95 是压测**观察值**，取决于机器、并发、文档数与模型响应速度，不代表固定承诺，也不应写进简历当作稳定指标；结果以每次实际运行输出为准。
- 也可用 `--rate-limit-test --chat-limit 20` 验证限流（见 11.6）；`--spoof-ip` 为每个请求生成随机公网样式 IP 写入 `X-Forwarded-For`，适合压测时避免被限流，但生产环境不要把它当作可信来源（`RateLimitFilter` 取 `X-Forwarded-For` 首个 IP，需由可信代理覆盖该头）。

### 11.11 演示后清理

```bash
cd backend
docker compose down          # 停止并移除容器，保留数据卷（grounded_pgdata / grounded_redisdata / grounded_data）
# docker compose down -v     # 需要清空数据库、Redis 与上传文件时才用（慎用）
```

清理后重新 `docker compose up -d --build` 会保留数据库/文档/缓存（若未 `-v`）；`-v` 后重新初始化：Flyway 重新建表、缓存为空、文档列表为空，11.2 需重新上传。

### 11.12 演示前检查清单

- [ ] `backend/.env` 的 `DASHSCOPE_API_KEY` 有效、模型支持 function calling；`CHAT_MODEL` 可用
- [ ] `docker compose ps` 三容器 `healthy`；`/health` 与 `/actuator/health` 正常；8080（或 `APP_PORT`）未被占用
- [ ] 三篇 `samples/*.md` 已上传且 `EMBEDDED`；准备 11.5 用的「没问过的问题」
- [ ] 11.6 前留出 60 秒干净窗口（或演示时跳过 11.6，改用 `--rate-limit-test`）
- [ ] 演示顺序：11.1 → 11.2 → 11.3 → 11.4 → 11.5 → 11.7 → 11.8 → 11.9 → 11.10；11.6 按需插入
- [ ] 已知边界：评测为 P0–P3 前 25 题旧结果；RAGAS/LLM-judge 未做；防击穿锁未做；Agent 不落库/不流式；删除无 UI
- [ ] 结束执行 `docker compose down`（不演示时）
