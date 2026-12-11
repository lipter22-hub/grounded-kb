package com.zhiyuan.kb.document.dto;

import java.time.OffsetDateTime;

/**
 * 文档信息（列表/详情接口返回）。
 *
 * @param id           文档 ID
 * @param originalName 原始文件名
 * @param contentType  上传时的 MIME 类型
 * @param sizeBytes    文件字节数
 * @param status       处理状态（UPLOADED/PARSING/CHUNKED/FAILED）
 * @param errorMessage 失败原因（成功时为空）
 * @param chunkCount   已切出的块数
 * @param createdAt    上传时间
 */
public record DocumentResponse(Long id,
                               String originalName,
                               String contentType,
                               Long sizeBytes,
                               String status,
                               String errorMessage,
                               Long chunkCount,
                               OffsetDateTime createdAt) {
}
