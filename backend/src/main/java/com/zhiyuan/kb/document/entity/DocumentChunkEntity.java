package com.zhiyuan.kb.document.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.OffsetDateTime;

/**
 * 文档切块实体，对应 document_chunk 表。
 *
 * <p>写入走 {@link com.zhiyuan.kb.document.mapper.DocumentChunkMapper#insertChunk}（metadata 需要 CAST 成 jsonb），
 * 本实体主要用于 MyBatis-Plus 的查询。</p>
 */
@TableName("document_chunk")
public class DocumentChunkEntity {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 所属文档 ID。 */
    private Long documentId;

    /** 文档内序号，从 0 开始，同一文档内唯一。 */
    private Integer chunkIndex;

    /** 切块后的正文。 */
    private String content;

    /** 粗略 token 数。 */
    private Integer tokenCount;

    /** 定位元数据（jsonb）：page、heading 等，读取时为 JSON 字符串。 */
    private String metadata;

    private OffsetDateTime createdAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getDocumentId() {
        return documentId;
    }

    public void setDocumentId(Long documentId) {
        this.documentId = documentId;
    }

    public Integer getChunkIndex() {
        return chunkIndex;
    }

    public void setChunkIndex(Integer chunkIndex) {
        this.chunkIndex = chunkIndex;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public Integer getTokenCount() {
        return tokenCount;
    }

    public void setTokenCount(Integer tokenCount) {
        this.tokenCount = tokenCount;
    }

    public String getMetadata() {
        return metadata;
    }

    public void setMetadata(String metadata) {
        this.metadata = metadata;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(OffsetDateTime createdAt) {
        this.createdAt = createdAt;
    }
}
