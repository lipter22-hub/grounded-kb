package com.zhiyuan.kb.document.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhiyuan.kb.document.entity.DocumentChunkEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

/**
 * document_chunk 表 Mapper。
 */
@Mapper
public interface DocumentChunkMapper extends BaseMapper<DocumentChunkEntity> {

    /**
     * 插入一个切块。metadata 是 jsonb 列，需要显式 CAST，否则 PostgreSQL 会报
     * "column metadata is of type jsonb but expression is of type character varying"。
     *
     * @return 影响行数
     */
    @Insert("""
            INSERT INTO document_chunk (document_id, chunk_index, content, token_count, metadata)
            VALUES (#{documentId}, #{chunkIndex}, #{content}, #{tokenCount}, CAST(#{metadataJson} AS jsonb))
            """)
    int insertChunk(@Param("documentId") Long documentId,
                    @Param("chunkIndex") int chunkIndex,
                    @Param("content") String content,
                    @Param("tokenCount") int tokenCount,
                    @Param("metadataJson") String metadataJson);

    /**
     * 写入切块向量。{@code embedding} 是 pgvector 的 vector 列，需要显式 CAST 文本字面量。
     *
     * @param id        切块 ID
     * @param embedding pgvector 文本字面量，如 {@code [0.1,0.2,...]}
     * @return 影响行数
     */
    @Update("UPDATE document_chunk SET embedding = CAST(#{embedding} AS vector) WHERE id = #{id}")
    int updateEmbedding(@Param("id") Long id, @Param("embedding") String embedding);
}
