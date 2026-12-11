package com.zhiyuan.kb.document.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhiyuan.kb.document.entity.DocumentChunkEntity;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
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

    /**
     * 批量统计多篇文档的切块数量，替代「文档列表逐行 count」造成的 N+1 查询。
     *
     * @param documentIds 文档 ID 列表（非空）
     * @return 每个文档对应的切块数（没有切块的文档不会出现在结果里）
     */
    @Select("""
            <script>
            SELECT document_id AS documentId, COUNT(*) AS chunkCount
            FROM document_chunk
            WHERE document_id IN
            <foreach collection="documentIds" item="documentId" open="(" separator="," close=")">#{documentId}</foreach>
            GROUP BY document_id
            </script>
            """)
    List<DocumentChunkCount> countByDocumentIds(@Param("documentIds") List<Long> documentIds);

    /**
     * 分页查询某文档的切块：LIMIT/OFFSET 走参数绑定，不再在 Java 里拼 SQL 字符串。
     *
     * @param documentId 文档 ID
     * @param size       每页条数
     * @param offset     偏移量
     * @return 按 chunk_index 升序的切块
     */
    @Select("""
            SELECT id, document_id, chunk_index, content, token_count, metadata, created_at
            FROM document_chunk
            WHERE document_id = #{documentId}
            ORDER BY chunk_index ASC
            LIMIT #{size} OFFSET #{offset}
            """)
    List<DocumentChunkEntity> selectPageChunks(@Param("documentId") Long documentId,
                                               @Param("size") int size,
                                               @Param("offset") long offset);
}
