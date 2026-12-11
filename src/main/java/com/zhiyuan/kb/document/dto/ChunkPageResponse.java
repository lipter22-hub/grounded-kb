package com.zhiyuan.kb.document.dto;

import java.util.List;

/**
 * 切块分页结果。
 *
 * @param total      总块数
 * @param page       当前页码（从 1 开始）
 * @param size       每页条数
 * @param totalPages 总页数
 * @param items      当前页的切块
 */
public record ChunkPageResponse(long total,
                                int page,
                                int size,
                                int totalPages,
                                List<DocumentChunkResponse> items) {
}
