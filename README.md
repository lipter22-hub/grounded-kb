# 知源知识库（Grounded KB）

面向文档的检索增强问答平台：文档解析、混合检索、Rerank、引用溯源与效果评测。

> 目标不是“接一个大模型接口”，而是把文档进入知识库到回答有依据这条链路做完整，并能用指标证明检索质量。

## 技术栈

- Java 21 / Spring Boot 3.5.x / Maven
- PostgreSQL + pgvector（向量检索）
- 阿里云 OSS（对象存储，保存文档原件）
- 后续接入 Embedding、LLM、BM25、Rerank
- Redis（缓存/限流，后续）
- Vue 3（最简管理界面，后续）

## 当前进度

- [x] Day 0：项目骨架、健康检查、PostgreSQL + pgvector 编排
- [x] Day 1：文档上传、元数据表结构
- [x] Day 2：文档解析与 Chunk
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
├─ config/       # 配置装配（阿里云 OSS 等）
├─ storage/      # 文件存储抽象与 OSS 实现
├─ document/     # 文档上传、解析、切块、元数据
├─ embedding/    # 向量化
├─ retrieval/    # 向量检索、BM25、融合、Rerank
├─ chat/         # 问答、引用、SSE
└─ eval/         # 评测集与指标
```

## 本地启动

启动前先配置 OSS 密钥（RAM 子账号，仅授予 `grounded-kb` bucket 的读写权限，不要用主账号 AK）：

```bash
export ALIYUN_OSS_ACCESS_KEY_ID=...
export ALIYUN_OSS_ACCESS_KEY_SECRET=...
```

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

上传成功后异步执行「解析 → 切块 → 写入 `document_chunk`」，文档状态按
`UPLOADED → PARSING → CHUNKED` 流转；解析失败则变 `FAILED` 并写入 `error_message`，可手动重新解析。

### 文档接口

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/documents` | 上传文档（multipart，字段 `file`） |
| GET | `/api/documents` | 文档列表（含状态与 chunk 数） |
| GET | `/api/documents/{id}` | 文档详情 |
| GET | `/api/documents/{id}/chunks?page=1&size=50` | 分页查看切块（`size` 1~100） |
| POST | `/api/documents/{id}/parse` | 手动重新解析（仅 `UPLOADED`/`FAILED` 状态允许） |

```bash
curl -F "file=@README.md" http://localhost:8080/api/documents   # 上传，返回 id
curl http://localhost:8080/api/documents/1                       # 看状态与 chunk 数
curl "http://localhost:8080/api/documents/1/chunks?page=1&size=10"  # 看切块内容
```

## 测试

```bash
mvn test
```

- 单元测试使用 Mockito 模拟文件存储，不访问 OSS，不依赖网络；
- 集成测试用 Testcontainers 启动 `pgvector/pgvector:pg17`（需本机 Docker），文件存储替换为内存实现；无 Docker 时整类自动跳过；
- 集成测试覆盖完整管道：上传 → 异步解析 → 切块入库 → 查询接口；坏文件变 `FAILED`、失败后重试、`CHUNKED` 文档重解析返回 409；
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
