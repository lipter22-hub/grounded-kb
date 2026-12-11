package com.zhiyuan.kb.retrieval;

import com.zhiyuan.kb.common.exception.BusinessException;
import com.zhiyuan.kb.embedding.EmbeddingClient;
import com.zhiyuan.kb.retrieval.dto.SearchRequest;
import com.zhiyuan.kb.retrieval.dto.SearchResponse;
import com.zhiyuan.kb.retrieval.dto.SearchResult;
import com.zhiyuan.kb.retrieval.model.FusedChunk;
import com.zhiyuan.kb.retrieval.model.RetrievedChunk;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * 混合召回服务：把查询向量化后，同时走向量召回与 BM25 关键词召回，再用 RRF 融合。
 *
 * <p>召回链路：query → Embedding → 向量 topN + 关键词 topN → RRF → topK。</p>
 */
@Service
public class RetrievalService {

    private static final Logger log = LoggerFactory.getLogger(RetrievalService.class);

    private static final int DEFAULT_TOP_K = 5;
    private static final int MAX_TOP_K = 20;
    private static final int DEFAULT_CANDIDATES = 20;
    private static final int MAX_CANDIDATES = 100;
    private static final int MAX_QUERY_LENGTH = 500;

    private final EmbeddingClient embeddingClient;
    private final VectorRetriever vectorRetriever;
    private final KeywordRetriever keywordRetriever;
    private final RrfFuser rrfFuser;

    public RetrievalService(EmbeddingClient embeddingClient,
                            VectorRetriever vectorRetriever,
                            KeywordRetriever keywordRetriever,
                            RrfFuser rrfFuser) {
        this.embeddingClient = embeddingClient;
        this.vectorRetriever = vectorRetriever;
        this.keywordRetriever = keywordRetriever;
        this.rrfFuser = rrfFuser;
    }

    /**
     * 执行一次混合召回。
     *
     * @param request 检索参数
     * @return 融合后的检索结果
     */
    public SearchResponse search(SearchRequest request) {
        String query = request == null || request.query() == null ? "" : request.query().trim();
        if (query.isEmpty()) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "查询内容不能为空");
        }
        if (query.length() > MAX_QUERY_LENGTH) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "查询内容过长（最多 " + MAX_QUERY_LENGTH + " 字）");
        }
        int topK = clamp(request.topK(), DEFAULT_TOP_K, 1, MAX_TOP_K);
        int candidates = clamp(request.candidates(), DEFAULT_CANDIDATES, 1, MAX_CANDIDATES);

        long startedAt = System.nanoTime();
        float[] queryVector = embeddingClient.embedAll(List.of(query)).get(0);
        List<RetrievedChunk> vectorHits = vectorRetriever.retrieve(queryVector, candidates);
        List<RetrievedChunk> keywordHits = keywordRetriever.retrieve(query, candidates);
        List<FusedChunk> fused = rrfFuser.fuse(vectorHits, keywordHits, topK);

        List<SearchResult> results = fused.stream().map(RetrievalService::toSearchResult).toList();
        log.info("混合召回 query={} topK={} candidates={} vectorHits={} keywordHits={} fused={} costMs={}",
                query, topK, candidates, vectorHits.size(), keywordHits.size(), results.size(),
                (System.nanoTime() - startedAt) / 1_000_000);
        return new SearchResponse(query, results);
    }

    private static SearchResult toSearchResult(FusedChunk chunk) {
        return new SearchResult(
                chunk.getDocumentId(),
                chunk.getDocumentName(),
                chunk.getChunkId(),
                chunk.getChunkIndex(),
                chunk.getHeading(),
                chunk.getContent(),
                chunk.getVectorScore(),
                chunk.getVectorRank(),
                chunk.getKeywordScore(),
                chunk.getKeywordRank(),
                chunk.getFusedScore());
    }

    private static int clamp(Integer value, int defaultValue, int min, int max) {
        int actual = value == null ? defaultValue : value;
        return Math.max(min, Math.min(max, actual));
    }
}
