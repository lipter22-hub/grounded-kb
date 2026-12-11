package com.zhiyuan.kb.retrieval.mapper;

import com.zhiyuan.kb.retrieval.model.RetrievedChunk;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 检索相关的只读查询（跨 document / document_chunk 两张表）。
 */
@Mapper
public interface ChunkRetrievalMapper {

    /**
     * 向量召回：按 pgvector 余弦距离取最近的 limit 个切块，score = 1 - 余弦距离（越大越相似）。
     *
     * @param vector pgvector 文本字面量，如 {@code [0.1,0.2,...]}
     * @param limit  候选数量
     * @return 按相似度降序的候选切块
     */
    @Select("""
            SELECT c.id AS chunk_id,
                   c.document_id AS document_id,
                   d.original_name AS document_name,
                   c.chunk_index AS chunk_index,
                   coalesce(c.metadata->>'heading', '') AS heading,
                   c.content AS content,
                   1 - (c.embedding <=> CAST(#{vector} AS vector)) AS score
            FROM document_chunk c
            JOIN document d ON d.id = c.document_id
            WHERE c.embedding IS NOT NULL
            ORDER BY c.embedding <=> CAST(#{vector} AS vector), c.id
            LIMIT #{limit}
            """)
    List<RetrievedChunk> selectByVector(@Param("vector") String vector, @Param("limit") int limit);

    /**
     * 关键词召回的数据源：读取所有已向量化的切块（演示规模下在应用层构建 BM25 索引）。
     *
     * <p>PostgreSQL 自带全文检索缺少中文分词能力，所以关键词路在应用层做（见
     * {@link com.zhiyuan.kb.retrieval.bm25.Bm25Index}）；数据量大了应换成 zhparser / 专用检索库。</p>
     *
     * @return 全部已向量化切块
     */
    @Select("""
            SELECT c.id AS chunk_id,
                   c.document_id AS document_id,
                   d.original_name AS document_name,
                   c.chunk_index AS chunk_index,
                   coalesce(c.metadata->>'heading', '') AS heading,
                   c.content AS content
            FROM document_chunk c
            JOIN document d ON d.id = c.document_id
            WHERE c.embedding IS NOT NULL
            ORDER BY c.id
            """)
    List<RetrievedChunk> selectAllIndexed();
}
