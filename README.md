# 知源知识库（Grounded KB）

面向文档的检索增强问答平台：文档解析、混合检索、Rerank、引用溯源与效果评测。

仓库按前后端同级拆分：

| 目录 | 内容 | 技术 |
|---|---|---|
| [`backend/`](backend/README.md) | 后端服务：上传 / 解析 / 切块 / 向量化 / 混合检索 / 问答 / 评测 | Java 21、Spring Boot 3.5、PostgreSQL + pgvector、阿里云 OSS |
| [`frontend/`](frontend/README.md) | 管理界面：文档管理、知识问答、评测报告 | 原生 HTML / CSS / JS（最简实现，免构建） |

## 快速开始

```bash
# 1. 启动数据库（pgvector）
cd backend
docker compose up -d

# 2. 配置环境变量（不要提交到 Git）
#    ALIYUN_OSS_ACCESS_KEY_ID / ALIYUN_OSS_ACCESS_KEY_SECRET：OSS RAM 子账号
#    DASHSCOPE_API_KEY：阿里云百炼 API Key（Embedding / Rerank / LLM）

# 3. 启动后端
mvn spring-boot:run
```

浏览器打开 **http://localhost:8080/**：后端同时托管 `frontend/` 静态页面，前端请求 `/api/**` 同源，无需处理跨域。

```bash
# 运行后端测试（需 Docker，用于 Testcontainers）
cd backend
mvn test
```

## 文档索引

- 后端说明与接口文档：[`backend/README.md`](backend/README.md)
- 5 分钟演示脚本与每日验收：[`backend/docs/DEMO.md`](backend/docs/DEMO.md)
- 面试问题准备清单：[`backend/docs/INTERVIEW.md`](backend/docs/INTERVIEW.md)
- 需求交接文档：[`backend/HANDOFF.md`](backend/HANDOFF.md)

## 结构约定

```text
grounded-kb/
├─ backend/    # 后端（Maven 工程根，含 docker-compose.yml）
├─ frontend/   # 前端（纯静态，后端直接托管）
└─ README.md   # 本文件：项目总览
```

前后端可以独立部署：前端任何静态服务器都能托管（需给后端配 CORS）；开发/演示阶段为简单起见由后端直接托管 `../frontend/`。
