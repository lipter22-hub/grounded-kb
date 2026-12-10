package com.zhiyuan.kb.document.dto;

/**
 * 文档上传成功后的返回数据。
 *
 * @param id           文档 ID
 * @param originalName 清洗后的原始文件名
 * @param status       文档状态
 */
public record DocumentUploadResponse(Long id, String originalName, String status) {
}
