package com.zhiyuan.kb.document.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.OffsetDateTime;

/**
 * 文档元数据实体，对应 document 表。
 */
@TableName("document")
public class DocumentEntity {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 原始文件名（已做路径穿越清洗）。 */
    private String originalName;

    /** OSS 对象 key（形如 documents/<uuid>.<ext>），对应列 storage_key（V2 迁移）。 */
    private String storageKey;

    /** 上传时的 MIME 类型，可能为空。 */
    private String contentType;

    /** 文件字节数。 */
    private Long sizeBytes;

    /** 处理状态，Day 1 固定为 UPLOADED。 */
    private String status;

    /** 处理失败时的错误信息，Day 1 为空。 */
    private String errorMessage;

    /** 完成向量化的时间（EMBEDDED 状态时写入，对应 V3 迁移新增列 embedded_at）。 */
    private OffsetDateTime embeddedAt;

    private OffsetDateTime createdAt;

    private OffsetDateTime updatedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getOriginalName() {
        return originalName;
    }

    public void setOriginalName(String originalName) {
        this.originalName = originalName;
    }

    public String getStorageKey() {
        return storageKey;
    }

    public void setStorageKey(String storageKey) {
        this.storageKey = storageKey;
    }

    public String getContentType() {
        return contentType;
    }

    public void setContentType(String contentType) {
        this.contentType = contentType;
    }

    public Long getSizeBytes() {
        return sizeBytes;
    }

    public void setSizeBytes(Long sizeBytes) {
        this.sizeBytes = sizeBytes;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public void setErrorMessage(String errorMessage) {
        this.errorMessage = errorMessage;
    }

    public OffsetDateTime getEmbeddedAt() {
        return embeddedAt;
    }

    public void setEmbeddedAt(OffsetDateTime embeddedAt) {
        this.embeddedAt = embeddedAt;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(OffsetDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public OffsetDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(OffsetDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
