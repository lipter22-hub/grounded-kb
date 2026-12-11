package com.zhiyuan.kb.retrieval;

import com.zhiyuan.kb.embedding.VectorFormatter;
import com.zhiyuan.kb.retrieval.mapper.ChunkRetrievalMapper;
import com.zhiyuan.kb.retrieval.model.RetrievedChunk;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * 向量召回：调用 pgvector 的余弦距离近邻检索。
 */
@Component
public class VectorRetriever {

    private final ChunkRetrievalMapper chunkRetrievalMapper;

    public VectorRetriever(ChunkRetrievalMapper chunkRetrievalMapper) {
        this.chunkRetrievalMapper = chunkRetrievalMapper;
    }

    /**
     * 按查询向量召回 topN 切块。
     *
     * @param queryVector 查询向量
     * @param limit       召回条数
     * @return 按相似度降序的候选，rank 从 1 开始
     */
    public List<RetrievedChunk> retrieve(float[] queryVector, int limit) {
        List<RetrievedChunk> chunks = chunkRetrievalMapper.selectByVector(
                VectorFormatter.toPgVectorLiteral(queryVector), limit);
        for (int index = 0; index < chunks.size(); index++) {
            chunks.get(index).setRank(index + 1);
        }
        return chunks;
    }
}
