# 项目学习计划（从 0 讲清这个项目）

> 目标：跟着学完 6 讲，能不看代码讲清「上传 → 解析 → 切块 → 向量化 → 检索 → 问答 → 评测」全链路，并能回答面试追问。
> 方式：每讲 = 讲解 20~30 分钟 + 浏览器/IDE 实操 + 3 道自测题；随时打断提问。
> 前置：数据库/前端已在运行（5173 / 8080），后端由你启动；环境变量 `ALIYUN_OSS_ACCESS_KEY_ID/SECRET`、`DASHSCOPE_API_KEY` 已配。

## 学习地图

| 讲 | 主题 | 讲完你能回答 |
|---|---|---|
| 第 1 讲 | 全局地图：项目是什么、三个页面、三条链路、目录结构 | 项目解决什么问题？一次上传/一次问答分别发生了什么？ |
| 第 2 讲 | 后端骨架：Spring Boot 分层、统一响应、异常、配置、Flyway | 一个请求从浏览器到数据库经过哪些类？配置在哪里改？ |
| 第 3 讲 | 文档链路：上传校验 → OSS → 异步管道 → 解析器 → 切块器 | 为什么上传要异步？切块怎么切？失败怎么重试？ |
| 第 4 讲 | 检索链路：Embedding、pgvector、BM25、RRF、Rerank | 为什么向量不够？RRF 是什么？Rerank 解决什么？ |
| 第 5 讲 | 问答链路：ChatService、SSE、引用、拒答 + 工程化（状态机/事务/限流/恢复） | 引用怎么做的？为什么这样拒答？限流和恢复怎么实现？ |
| 第 6 讲 | 评测链路 + 前端 + 面试讲法 | 指标怎么算？评测有什么局限？简历上怎么写？ |

## 第 1 讲：全局地图

**一句话**：给团队文档库做「能引用原文、会拒答」的智能问答 —— 上传文档，提问，系统先检索再让大模型回答，并标出依据。

**三条链路（用户视角）**

1. 上传链路：文件 → OSS 存原件 → DB 记元数据（`UPLOADED`）→ 后台异步：解析 → 切块（`CHUNKED`）→ 向量化（`EMBEDDED`）
2. 问答链路：问题 → 向量化 → 向量召回 + 关键词（BM25）召回 → RRF 融合 → Rerank 精排 → 拼 prompt 给大模型 → SSE 流式回答 + `[n]` 引用；资料不够就拒答
3. 评测链路：25 道题 → 三组策略（纯向量 / +BM25 / +Rerank）→ Recall、MRR、引用准确率、拒答、P95 → 前端评测页展示

**外部依赖 3 个**（两把钥匙）
- PostgreSQL + pgvector（本机 Docker 容器）
- 阿里云 OSS（存原件，AK 环境变量）
- DashScope 模型网关（Embedding / Rerank / LLM，`sk-` Key 环境变量）

**目录地图**
```text
grounded-kb/
├─ backend/                    # Maven 工程（在这个目录执行 mvn）
│  ├─ src/main/java/com/zhiyuan/kb/
│  │  ├─ common/               # 统一响应 ApiResponse、异常、限流
│  │  ├─ config/               # 各类 Properties、线程池、OSS 配置
│  │  ├─ document/             # 上传/解析/切块/状态机（Day 1-2）
│  │  ├─ embedding/            # DashScope Embedding 客户端（Day 3）
│  │  ├─ retrieval/            # pgvector + BM25 + RRF（Day 4）
│  │  ├─ rerank/               # 精排（Day 5）
│  │  ├─ chat/                 # 问答 + SSE + 引用 + 拒答（Day 5）
│  │  ├─ evaluation/           # 评测报告接口（Day 6/8）
│  │  └─ storage/              # OSS 文件存储抽象
│  ├─ src/test/java/...        # 133 个测试（单元 / 集成 / 评测）
│  ├─ docs/                    # 架构图、演示脚本、面试清单、本学习计划
│  ├─ samples/、eval/          # 演示文档、评测集与报告
│  └─ docker-compose.yml
├─ frontend/                   # Vue 3 + Vite 三页面
└─ README.md
```

**5 分钟实操（浏览器）**
1. http://localhost:5173 → 文档管理：上传 `backend/samples/product-guide.md`，观察状态 `UPLOADED → PARSING → CHUNKED → EMBEDDED`
2. 知识问答：问「产品支持哪些文件格式？」，看流式回答和 `[n]` 引用（点开右侧引用卡片）
3. 同一页问「今天天气怎么样」，看拒答
4. 评测报告：看三组策略的指标表

## 自测题（第 1 讲，答完我下一讲开头对答案）

1. 上传完成后，文档状态会依次经过哪几个值？为什么不会一步到 `EMBEDDED`？
2. 问答时答案里的 `[n]` 编号是从哪里来的、前端点开看到的是什么？
3. 这个项目依赖哪三个外部服务？各自负责什么？

## 关键文档索引

- [ARCHITECTURE.md](ARCHITECTURE.md)：架构图 / 链路图 / 状态机 / 数据模型 / 取舍表
- [DEMO.md](DEMO.md)：5 分钟演示脚本、每日完成标志
- [INTERVIEW.md](INTERVIEW.md)：面试高频问题与答题口径
- [RESUME.md](RESUME.md)：简历描述草稿
