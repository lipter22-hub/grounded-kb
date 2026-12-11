package com.zhiyuan.kb.document.dto;

/**
 * 单个切块（文档 chunk 列表接口返回）。
 *
 * @param documentId 所属文档 ID
 * @param chunkIndex 文档内序号（从 0 开始）
 * @param content    切块正文
 * @param tokenCount 粗略 token 数
 * @param metadata   定位元数据 JSON 字符串（page/heading 等）
 */
public record DocumentChunkResponse(Long documentId,
                                    Integer chunkIndex,
                                    String content,
                                    Integer tokenCount,
                                    String metadata) {
}
