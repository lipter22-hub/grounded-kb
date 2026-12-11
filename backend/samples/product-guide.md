# 知源知识库产品手册

## 产品定位
知源知识库是一个文档检索增强问答（RAG）平台。用户上传团队文档后，可以直接用自然语言提问，系统先检索文档中的相关片段，再让大模型基于片段回答，并给出 [编号] 引用，方便核对原文。

## 支持的文件格式
支持 PDF、Word（docx）、Markdown（md）、纯文本（TXT）四种格式。旧版 .doc 不支持，请先另存为 .docx。扫描版 PDF 属于图片，系统不做 OCR，无法解析出文字。

## 上传限制
单个文件最大 20MB；空文件会被拒绝；文件名最长 255 个字符，路径穿越等非法字符会被清洗，避免写到系统目录之外。

## 文档处理状态
文档从上传到可用会经历四个状态：UPLOADED（已上传）、PARSING（解析切块中）、CHUNKED（切块完成）、EMBEDDED（向量化完成，可检索）。任何一步失败会进入 FAILED，并记录中文错误原因。

## 重新解析
只有 UPLOADED 和 FAILED 状态的文档允许重新解析；已经是 CHUNKED 或 EMBEDDED 的文档再次触发会返回 409 冲突，防止重复处理。

## 切块参数
切块默认参数：每块最多 500 个字符，相邻块重叠 50 个字符，最小块 30 个字符。切分时优先在句末（句号、问号、分号、换行）断开，避免把一句话切成两半。

## 文件存储
文档原件保存在阿里云 OSS，对象 key 使用 UUID 命名，数据库里只保存 storage_key 和原始文件名 original_name，避免文件名冲突和被猜出地址。

## 接口一览
文档接口：POST /api/documents 上传，GET /api/documents 列表，GET /api/documents/{id} 详情，GET /api/documents/{id}/chunks 切块，POST /api/documents/{id}/parse 重新解析。检索接口：POST /api/search。问答接口：POST /api/chat 同步问答、POST /api/chat/stream 流式问答（SSE）。
