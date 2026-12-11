package com.zhiyuan.kb.document.mapper;

/**
 * 「文档 → 切块数量」查询结果行，用于列表页一次性批量统计，避免逐文档 count 的 N+1 查询。
 */
public class DocumentChunkCount {

    private Long documentId;
    private Long chunkCount;

    public Long getDocumentId() {
        return documentId;
    }

    public void setDocumentId(Long documentId) {
        this.documentId = documentId;
    }

    public Long getChunkCount() {
        return chunkCount;
    }

    public void setChunkCount(Long chunkCount) {
        this.chunkCount = chunkCount;
    }
}
