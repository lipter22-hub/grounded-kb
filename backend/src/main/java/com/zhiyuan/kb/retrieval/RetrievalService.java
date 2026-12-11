package com.zhiyuan.kb.retrieval;

import com.zhiyuan.kb.common.exception.BusinessException;
import com.zhiyuan.kb.embedding.EmbeddingClient;
import com.zhiyuan.kb.retrieval.dto.SearchRequest;
import com.zhiyuan.kb.retrieval.dto.SearchResponse;
import com.zhiyuan.kb.retrieval.dto.SearchResult;
import com.zhiyuan.kb.retrieval.model.FusedChunk;
import com.zhiyuan.kb.retrieval.model.RetrievedChunk;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * 混合召回服务：把查询向量化后，并行走向量召回与 BM25 关键词召回，再用 RRF 融合。
 *
 * <p>召回链路：query → Embedding → (向量 topN ∥ 关键词 topN) → RRF → topK。</p>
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
    private final Executor retrievalExecutor;

    public RetrievalService(EmbeddingClient embeddingClient,
                            VectorRetriever vectorRetriever,
                            KeywordRetriever keywordRetriever,
                            RrfFuser rrfFuser,
                            @Qualifier("retrievalExecutor") Executor retrievalExecutor) {
        this.embeddingClient = embeddingClient;
        this.vectorRetriever = vectorRetriever;
        this.keywordRetriever = keywordRetriever;
        this.rrfFuser = rrfFuser;
        this.retrievalExecutor = retrievalExecutor;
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
        List<FusedChunk> fused = retrieve(query, topK, candidates);

        List<SearchResult> results = fused.stream().map(RetrievalService::toSearchResult).toList();
        log.debug("检索接口请求完成 query={} topK={} results={} costMs={}",
                query, topK, results.size(), (System.nanoTime() - startedAt) / 1_000_000);
        return new SearchResponse(query, results);
    }

    /**
     * 执行两路召回 + RRF 融合，返回融合结果（供检索接口与问答链路复用，不对外暴露）。
     *
     * <p>两路召回互不依赖，用 retrievalExecutor 并行执行；embedding 是前置串行步骤，单独计时。</p>
     *
     * @param query      查询文本（调用方保证非空）
     * @param topK       融合后返回条数
     * @param candidates 每路召回条数
     * @return 融合后的切块列表（按融合分降序）
     */
    public List<FusedChunk> retrieve(String query, int topK, int candidates) {
        long startedAt = System.nanoTime();

        float[] queryVector = embeddingClient.embedAll(List.of(query)).get(0);
        long embedMs = elapsedMillis(startedAt);

        long recallStart = System.nanoTime();
        CompletableFuture<List<RetrievedChunk>> vectorFuture =
                CompletableFuture.supplyAsync(() -> vectorRetriever.retrieve(queryVector, candidates), retrievalExecutor);
        CompletableFuture<List<RetrievedChunk>> keywordFuture =
                CompletableFuture.supplyAsync(() -> keywordRetriever.retrieve(query, candidates), retrievalExecutor);
        List<RetrievedChunk> vectorHits;
        List<RetrievedChunk> keywordHits;
        try {
            CompletableFuture.allOf(vectorFuture, keywordFuture).join();
            vectorHits = vectorFuture.join();
            keywordHits = keywordFuture.join();
        } catch (CompletionException e) {
            vectorFuture.cancel(true);
            keywordFuture.cancel(true);
            log.error("召回阶段失败 query={}", query, e.getCause());
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR, "检索服务暂时不可用，请稍后重试");
        }
        long recallMs = elapsedMillis(recallStart);

        long fusionStart = System.nanoTime();
        List<FusedChunk> fused = rrfFuser.fuse(vectorHits, keywordHits, topK);
        long fusionMs = elapsedMillis(fusionStart);

        log.info("混合召回 query={} topK={} candidates={} vectorHits={} keywordHits={} fused={} "
                        + "embedMs={} recallMs={} fusionMs={} totalMs={}",
                query, topK, candidates, vectorHits.size(), keywordHits.size(), fused.size(),
                embedMs, recallMs, fusionMs, elapsedMillis(startedAt));
        return fused;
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

    private static long elapsedMillis(long startedAtNanos) {
        return (System.nanoTime() - startedAtNanos) / 1_000_000;
    }

    private static int clamp(Integer value, int defaultValue, int min, int max) {
        int actual = value == null ? defaultValue : value;
        return Math.max(min, Math.min(max, actual));
    }
}
