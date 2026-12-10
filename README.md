# 知源知识库（Grounded KB）

面向文档的检索增强问答平台：文档解析、混合检索、Rerank、引用溯源与效果评测。

> 目标不是“接一个大模型接口”，而是把文档进入知识库到回答有依据这条链路做完整，并能用指标证明检索质量。

## 技术栈

- Java 21 / Spring Boot 3.5.x / Maven
- PostgreSQL + pgvector（向量检索）
- 后续接入 Embedding、LLM、BM25、Rerank
- Redis（缓存/限流，后续）
- Vue 3（最简管理界面，后续）

## 当前进度

- [x] Day 0：项目骨架、健康检查、PostgreSQL + pgvector 编排
- [x] Day 1：文档上传、元数据表结构
- [ ] Day 2：文档解析与 Chunk
- [ ] Day 3：Embedding 与向量索引
- [ ] Day 4：向量 + BM25 混合召回
- [ ] Day 5：Rerank、引用溯源、SSE 问答
- [ ] Day 6：评测集与指标
- [ ] Day 7：限流、异常处理、任务状态
- [ ] Day 8：最简前端、测试
- [ ] Day 9：README/简历项目描述、面试防守
- [ ] Day 10：缓冲、演示、复盘

## 目录约定

```text
src/main/java/com/zhiyuan/kb/
├─ common/       # 通用响应、异常、配置
├─ document/     # 文档上传、解析、切块、元数据
├─ embedding/    # 向量化
├─ retrieval/    # 向量检索、BM25、融合、Rerank
├─ chat/         # 问答、引用、SSE
└─ eval/         # 评测集与指标
```

## 本地启动

```bash
docker compose up -d
mvn spring-boot:run
curl http://localhost:8080/health
```

预期返回：

```json
{"status":"UP","service":"grounded-kb"}
```

上传文档（支持 `pdf` / `docx` / `txt` / `md`，单文件不超过 20MB）：

```bash
curl -F "file=@README.md" http://localhost:8080/api/documents
```

预期返回：

```json
{"code":200,"message":"success","data":{"id":1,"originalName":"README.md","status":"UPLOADED"}}
```

## 设计原则

1. 先跑通完整链路，再优化单点。
2. 每个检索策略都要有评测数据支撑，不凭感觉调参。
3. 回答必须有引用；检索不到时要明确说不知道。
4. 不虚构用户量、QPS 等无法验证的指标。
