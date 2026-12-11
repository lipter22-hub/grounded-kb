# 前端（frontend/）

知源知识库的管理界面，纯静态 HTML / CSS / JS，无需构建、无需安装 Node。

## 目录

```text
frontend/
├─ index.html        # 单页应用入口：文档管理 / 知识问答 / 评测报告
├─ assets/
│  ├─ style.css      # 样式
│  └─ app.js         # 页面逻辑（调用 /api/**）
└─ README.md
```

## 开发与演示

页面由后端直接托管：在 `backend/` 目录执行 `mvn spring-boot:run` 后访问
`http://localhost:8080/`（`../frontend/` 已挂到静态资源路径，接口同源）。

也可以单独起静态服务器调试（需给后端配置 CORS）：

```bash
cd frontend
python -m http.server 5500
```

## 当前进度

- [x] 目录与占位页、后端托管链路（Day 8 第一步）
- [ ] 文档管理页：上传、列表、状态轮询、chunk 查看、失败重试
- [ ] 知识问答页：SSE 流式回答、`[n]` 引用可展开、拒答提示
- [ ] 评测报告页：`eval/report.md` 指标表格与策略对比
