package com.zhiyuan.kb.rerank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.zhiyuan.kb.config.RerankProperties;
import com.zhiyuan.kb.retrieval.model.FusedChunk;
import com.zhiyuan.kb.retrieval.model.RetrievedChunk;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

/**
 * RerankService 单元测试：验证客户端排序、无客户端/客户端失败时的降级、候选数量与默认 topN。
 */
class RerankServiceTest {

    private RerankClient rerankClient;
    private RerankService rerankService;

    @BeforeEach
    void setUp() {
        rerankClient = mock(RerankClient.class);
        RerankProperties properties = new RerankProperties();
        properties.setTopN(5);
        rerankService = new RerankService(provider(rerankClient), properties);
    }

    @Test
    void rerank_appliesClientOrdering() {
        FusedChunk first = fused(1L, "文档一");
        FusedChunk second = fused(2L, "文档二");
        when(rerankClient.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankHit(1, 0.95), new RerankHit(0, 0.30)));

        List<RerankedChunk> reranked = rerankService.rerank("问题", List.of(first, second), 2);

        assertThat(reranked).hasSize(2);
        assertThat(reranked.get(0).getChunk().getChunkId()).isEqualTo(2L);
        assertThat(reranked.get(0).getScore()).isEqualTo(0.95);
        assertThat(reranked.get(0).getRank()).isEqualTo(1);
        assertThat(reranked.get(0).isRerankApplied()).isTrue();
        assertThat(reranked.get(1).getChunk().getChunkId()).isEqualTo(1L);
        assertThat(reranked.get(1).getRank()).isEqualTo(2);
    }

    @Test
    void rerank_emptyCandidates_returnsEmpty() {
        assertThat(rerankService.rerank("问题", List.of(), 5)).isEmpty();
        verifyNoInteractions(rerankClient);
    }

    @Test
    void rerank_noClient_fallsBackToRrfOrder() {
        RerankService serviceWithoutClient = new RerankService(provider(null), new RerankProperties());
        FusedChunk first = fused(1L, "文档一");
        FusedChunk second = fused(2L, "文档二");

        List<RerankedChunk> reranked = serviceWithoutClient.rerank("问题", List.of(first, second), 5);

        assertThat(reranked).hasSize(2);
        assertThat(reranked.get(0).getChunk().getChunkId()).isEqualTo(1L);
        assertThat(reranked.get(0).getScore()).isEqualTo(first.getFusedScore());
        assertThat(reranked.get(0).isRerankApplied()).isFalse();
    }

    @Test
    void rerank_clientFailure_fallsBackToRrfOrder() {
        FusedChunk first = fused(1L, "文档一");
        FusedChunk second = fused(2L, "文档二");
        doThrow(new RerankException("rerank 服务不可用"))
                .when(rerankClient).rerank(anyString(), anyList(), anyInt());

        List<RerankedChunk> reranked = rerankService.rerank("问题", List.of(first, second), 5);

        assertThat(reranked).hasSize(2);
        assertThat(reranked.get(0).getChunk().getChunkId()).isEqualTo(1L);
        assertThat(reranked.get(0).isRerankApplied()).isFalse();
    }

    @Test
    void rerank_clientResultLimitedToRequestedTopN() {
        FusedChunk first = fused(1L, "文档一");
        FusedChunk second = fused(2L, "文档二");
        when(rerankClient.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankHit(0, 0.9), new RerankHit(1, 0.8)));

        List<RerankedChunk> reranked = rerankService.rerank("问题", List.of(first, second), 1);

        assertThat(reranked).hasSize(1);
        assertThat(reranked.get(0).getChunk().getChunkId()).isEqualTo(1L);
    }

    @Test
    void rerank_usesDefaultTopNFromProperties() {
        List<FusedChunk> candidates = java.util.stream.IntStream.rangeClosed(1, 6)
                .mapToObj(id -> fused(id, "文档" + id))
                .toList();
        when(rerankClient.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankHit(0, 0.9)));

        rerankService.rerank("问题", candidates, 0);

        verify(rerankClient).rerank(anyString(), anyList(), eq(5));
    }

    // ---------------------------------------------------------------- helpers

    private static FusedChunk fused(long chunkId, String documentName) {
        RetrievedChunk retrieved = new RetrievedChunk();
        retrieved.setChunkId(chunkId);
        retrieved.setDocumentId(chunkId + 100);
        retrieved.setDocumentName(documentName);
        retrieved.setChunkIndex(0);
        retrieved.setHeading("标题");
        retrieved.setContent("内容");
        retrieved.setScore(0.5);
        retrieved.setRank((int) chunkId);
        FusedChunk chunk = new FusedChunk(retrieved);
        chunk.addVector(retrieved.getRank(), 0.5, 0.02);
        chunk.addKeyword(retrieved.getRank(), 0.5, 0.01);
        return chunk;
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<RerankClient> provider(RerankClient client) {
        ObjectProvider<RerankClient> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(client);
        return provider;
    }
}
