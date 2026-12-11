# 知源知识库（grounded-kb）接手说明

> 给新会话的 AI：请先完整读本文，再按“Day 1 任务”执行。
> 本项目与 `my_cms`（源点博客系统）完全独立，**禁止修改 my_cms 的任何文件**。

## 1. 项目定位

**知源知识库（Grounded KB）**：面向文档的检索增强问答平台。

重点不是“接一个大模型接口”，而是把下面这条链路做完整：

```text
文档上传 → 解析/清洗 → Chunk → Embedding → 向量库
→ 向量 + BM25 混合召回 → Rerank → LLM 回答（带引用）
→ 评测集与指标
```

最终要能回答这些问题：

- 为什么这样切 Chunk？
- 为什么向量召回不够，要加 BM25 和 Rerank？
- 引用溯源怎么实现？检索不到时怎么拒绝回答？
- 优化前后 Recall@5、MRR、P95 延迟是多少？

## 2. 当前状态（Day 0 已完成）

- 本地目录：`D:\IntelliJ IDEA 2025.3.4\JavaPrijectDownload\grounded-kb`
- 远程仓库：`https://gitee.com/Chg_Sloly/grounded-kb`
- 分支：`main`
- 首次提交：`53d562a chore: 初始化知源知识库项目骨架`
- Java 21 + Spring Boot 3.5.16，单模块 Maven
- 包名：`com.zhiyuan.kb`
- 已有：
  - `GroundedKbApplication`
  - `GET /health`（返回 `{"status":"UP","service":"grounded-kb"}`）
  - `docker-compose.yml`（PostgreSQL + pgvector）
  - `README.md`、`.gitignore`
- 已验证：
  - `mvn test` 通过
  - 应用启动后 `/health` 返回 200
- 当前阻塞：
  - Docker Desktop 当前没有运行，所以 PostgreSQL 容器还没启动
  - 需要先启动 Docker Desktop，等 `docker info` 正常后再执行 Day 1

## 3. 技术决策

- **单服务**，不要拆微服务，不要做第二个“源点博客系统”。
- 数据库：PostgreSQL + pgvector，一个库 `grounded_kb`。
- 持久层：MyBatis-Plus（与用户已有技术栈一致）。
- 迁移：Flyway，DDL 放 `src/main/resources/db/migration/`。
- 向量维度：先按 DashScope `text-embedding-v3` 的 1024 维预留。
- AI 框架：Day 3 再引入，Day 1 不接任何 LLM/Embedding。
- 不上认证、不做前端、不做管理后台，先把主链路跑通。
- 不虚构用户量、QPS、准确率；所有指标必须来自自己的评测集。

## 4. 目录约定

```text
grounded-kb/
├─ HANDOFF.md
├─ README.md
├─ docker-compose.yml
├─ pom.xml
└─ src/
   ├─ main/java/com/zhiyuan/kb/
   │  ├─ GroundedKbApplication.java
   │  ├─ common/          # 统一响应、异常、配置
   │  ├─ document/        # 文档上传、解析、Chunk、元数据
   │  ├─ embedding/       # 向量化
   │  ├─ retrieval/       # 向量/BM25/融合/Rerank
   │  ├─ chat/            # 问答、引用、SSE
   │  └─ eval/            # 评测
   ├─ main/resources/
   │  ├─ application.yml
   │  └─ db/migration/
   └─ test/java/com/zhiyuan/kb/
```

## 5. Day 1 任务（只做这些）

### 5.1 启动数据库并验证 pgvector

```bash
cd "D:\IntelliJ IDEA 2025.3.4\JavaPrijectDownload\grounded-kb"
docker compose up -d
docker compose ps
```

进入容器验证：

```bash
docker exec -it grounded-kb-postgres psql -U grounded -d grounded_kb -c "CREATE EXTENSION IF NOT EXISTS vector;"
docker exec -it grounded-kb-postgres psql -U grounded -d grounded_kb -c "SELECT extname FROM pg_extension WHERE extname='vector';"
```

验收：容器 healthy，`vector` 扩展存在。

### 5.2 增加依赖与数据库配置

在 `pom.xml` 增加：

- `mybatis-plus-spring-boot3-starter`
- `org.postgresql:postgresql`
- `flyway-core`
- `flyway-database-postgresql`

在 `application.yml` 增加数据源（本地默认值，允许环境变量覆盖）：

```yaml
spring:
  datasource:
    url: ${DB_URL:jdbc:postgresql://localhost:5432/grounded_kb}
    username: ${DB_USER:grounded}
    password: ${DB_PASSWORD:grounded}
    driver-class-name: org.postgresql.Driver
  servlet:
    multipart:
      max-file-size: 20MB
      max-request-size: 25MB

app:
  storage-dir: ${APP_STORAGE_DIR:./data/uploads}
```

### 5.3 建三张表

新建 `src/main/resources/db/migration/V1__init.sql`，至少包含：

```sql
CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE document (
    id BIGSERIAL PRIMARY KEY,
    original_name VARCHAR(255) NOT NULL,
    stored_path VARCHAR(500) NOT NULL,
    content_type VARCHAR(100),
    size_bytes BIGINT NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'UPLOADED',
    error_message TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE document_chunk (
    id BIGSERIAL PRIMARY KEY,
    document_id BIGINT NOT NULL REFERENCES document(id) ON DELETE CASCADE,
    chunk_index INT NOT NULL,
    content TEXT NOT NULL,
    token_count INT,
    embedding vector(1024),
    metadata JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (document_id, chunk_index)
);

CREATE TABLE qa_session (
    id BIGSERIAL PRIMARY KEY,
    question TEXT NOT NULL,
    answer TEXT,
    citations JSONB,
    latency_ms INT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
```

验收：Flyway 启动时自动执行，三张表存在。

### 5.4 实现文档上传接口

接口：`POST /api/documents`，`multipart/form-data`，字段名 `file`。

要求：

- 允许：`.pdf`、`.docx`、`.txt`、`.md`
- 拒绝空文件、不支持的类型、超过 20MB 的文件
- 文件保存到 `app.storage-dir`，用 `UUID` 作为存储文件名，保留原始文件名
- 向 `document` 插入一条记录，`status=UPLOADED`
- Day 1 不解析文件、不切 Chunk、不写向量
- 返回统一响应：

```json
{
  "code": 200,
  "message": "success",
  "data": {
    "id": 1,
    "originalName": "test.pdf",
    "status": "UPLOADED"
  }
}
```

建议实现：

- `common/api/ApiResponse<T>`
- `common/exception/BusinessException` + `GlobalExceptionHandler`
- `document/entity/DocumentEntity`
- `document/mapper/DocumentMapper`（MyBatis-Plus）
- `document/service/DocumentService`
- `document/controller/DocumentController`

### 5.5 测试与验收

至少覆盖：

- 上传合法文件成功：文件落盘、数据库有记录
- 空文件失败
- 不支持的类型失败
- 文件名路径穿越被清洗（如 `../../a.pdf`）

执行：

```bash
mvn test
```

手工验收：

```bash
curl -F "file=@README.md" http://localhost:8080/api/documents
docker exec -it grounded-kb-postgres psql -U grounded -d grounded_kb -c "SELECT id, original_name, status FROM document;"
```

## 6. 完成标准

Day 1 完成时必须提供：

1. `docker compose ps` 输出，PostgreSQL healthy
2. `vector` 扩展存在的查询输出
3. 三张表的 `\dt` 或 SQL 查询输出
4. `POST /api/documents` 成功响应
5. 文件落盘路径与数据库记录
6. `mvn test` 通过
7. `git diff` 摘要
8. 提交并推送到 Gitee，commit message 例如：
   `feat(day1): 增加文档上传与基础表结构`

## 7. 明确不做

- 不修改 `my_cms`
- 不拆微服务、不接 Nacos/网关
- 不接 LLM/Embedding/RAG（Day 3 再做）
- 不做前端/管理后台
- 不做登录鉴权
- 不编造指标
- 不把密钥、数据库密码提交到仓库

## 8. 给新会话的开场提示词

可以直接复制：

```text
请先读项目根目录的 HANDOFF.md。

项目：知源知识库（grounded-kb），Java 21 + Spring Boot 3.5.16，单模块 Maven，
包名 com.zhiyuan.kb，仓库 https://gitee.com/Chg_Sloly/grounded-kb。
当前 Day 0 已完成，提交 53d562a；Docker 尚未启动。

今天只做 Day 1：
1. 启动 PostgreSQL + pgvector，验证 vector 扩展
2. 用 Flyway 建 document、document_chunk、qa_session 三张表
3. 实现 POST /api/documents 上传文件（落盘 + 存元数据，不解析）
4. 写测试，mvn test 通过
5. 提交并推送

不要修改 my_cms。每步给出真实命令输出，不要只描述。
```
