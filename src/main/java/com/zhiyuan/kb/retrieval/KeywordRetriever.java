package com.zhiyuan.kb.retrieval;

import com.zhiyuan.kb.retrieval.bm25.Bm25Index;
import com.zhiyuan.kb.retrieval.mapper.ChunkRetrievalMapper;
import com.zhiyuan.kb.retrieval.model.RetrievedChunk;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 关键词召回：读取所有已向量化切块，在应用层构建 BM25 索引后检索。
 *
 * <p>每次查询重建索引（演示规模足够；规模化时应改为常驻索引或 ES/OpenSearch）。</p>
 */
@Component
public class KeywordRetriever {

    private final ChunkRetrievalMapper chunkRetrievalMapper;

    public KeywordRetriever(ChunkRetrievalMapper chunkRetrievalMapper) {
        this.chunkRetrievalMapper = chunkRetrievalMapper;
    }

    /**
     * 关键词召回 topN 切块。
     *
     * @param query 查询文本
     * @param limit 召回条数
     * @return 按 BM25 分数降序的候选，rank 从 1 开始；无命中时返回空列表
     */
    public List<RetrievedChunk> retrieve(String query, int limit) {
        List<RetrievedChunk> allChunks = chunkRetrievalMapper.selectAllIndexed();
        if (allChunks.isEmpty()) {
            return List.of();
        }
        List<Bm25Index.Doc> docs = allChunks.stream()
                .map(chunk -> new Bm25Index.Doc(chunk.getChunkId(), chunk.getContent()))
                .toList();
        List<Bm25Index.Hit> hits = new Bm25Index(docs).search(query, limit);
        if (hits.isEmpty()) {
            return List.of();
        }
        Map<Long, RetrievedChunk> chunkById = new HashMap<>();
        for (RetrievedChunk chunk : allChunks) {
            chunkById.put(chunk.getChunkId(), chunk);
        }
        List<RetrievedChunk> results = new ArrayList<>(hits.size());
        int rank = 1;
        for (Bm25Index.Hit hit : hits) {
            RetrievedChunk chunk = chunkById.get(hit.chunkId());
            if (chunk == null) {
                continue;
            }
            chunk.setScore(hit.score());
            chunk.setRank(rank++);
            results.add(chunk);
        }
        return results;
    }
}
