package com.zhiyuan.kb.rerank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.zhiyuan.kb.config.ChatProperties;
import com.zhiyuan.kb.retrieval.model.FusedChunk;
import com.zhiyuan.kb.retrieval.model.RetrievedChunk;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

/**
 * RerankService 单元测试：验证精排生效、未启用/失败时降级为 RRF 顺序。
 */
class RerankServiceTest {

    @Test
    void rerank_appliesClientOrdering() {
        RerankClient client = mock(RerankClient.class);
        when(client.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankHit(1, 0.9), new RerankHit(0, 0.4)));
        RerankService service = new RerankService(provider(client), chatProperties(5));

        List<RerankedChunk> result = service.rerank("问题", List.of(fused(1L, "A"), fused(2L, "B")), 2);

        assertThat(result).hasSize(2);
        assertThat(result.get(0).getChunk().getChunkId()).isEqualTo(2L);
        assertThat(result.get(0).getScore()).isEqualTo(0.9);
        assertThat(result.get(0).isRerankApplied()).isTrue();
        assertThat(result.get(0).getRank()).isEqualTo(1);
        assertThat(result.get(1).getRank()).isEqualTo(2);
    }

    @Test
    void rerank_noClient_passthroughRrfOrder() {
        RerankService service = new RerankService(provider(null), chatProperties(5));
        List<FusedChunk> candidates = List.of(
                fusedWithScore(1L, "A", 0.032),
                fusedWithScore(2L, "B", 0.020));

        List<RerankedChunk> result = service.rerank("问题", candidates, 1);

        assertThat(result).hasSize(1);
        assertThat(result.get(0).getChunk().getChunkId()).isEqualTo(1L);
        assertThat(result.get(0).isRerankApplied()).isFalse();
        assertThat(result.get(0).getScore()).isEqualTo(0.032);
    }

    @Test
    void rerank_clientFailure_degradesToPassthrough() {
        RerankClient client = mock(RerankClient.class);
        when(client.rerank(anyString(), anyList(), anyInt())).thenThrow(new RerankException("HTTP 500"));
        RerankService service = new RerankService(provider(client), chatProperties(5));

        List<RerankedChunk> result = service.rerank("问题", List.of(fused(1L, "A"), fused(2L, "B")), 2);

        assertThat(result).hasSize(2);
        assertThat(result).allSatisfy(ranked -> assertThat(ranked.isRerankApplied()).isFalse());
    }

    @Test
    void rerank_emptyCandidates_returnsEmpty() {
        RerankService service = new RerankService(provider(null), chatProperties(5));

        assertThat(service.rerank("问题", List.of(), 5)).isEmpty();
    }

    // ---------------------------------------------------------------- helpers

    @SuppressWarnings("unchecked")
    private static ObjectProvider<RerankClient> provider(RerankClient client) {
        ObjectProvider<RerankClient> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(client);
        return provider;
    }

    private static ChatProperties chatProperties(int topK) {
        ChatProperties properties = new ChatProperties();
        properties.setTopK(topK);
        properties.setMinScore(0.2);
        properties.setRetrievalCandidates(20);
        return properties;
    }

    private static FusedChunk fused(long chunkId, String documentName) {
        RetrievedChunk retrieved = new RetrievedChunk();
        retrieved.setChunkId(chunkId);
        retrieved.setDocumentId(chunkId + 100);
        retrieved.setDocumentName(documentName);
        retrieved.setChunkIndex(0);
        retrieved.setHeading("标题");
        retrieved.setContent("内容-" + documentName);
        retrieved.setScore(0.5);
        retrieved.setRank(1);
        return new FusedChunk(retrieved);
    }

    private static FusedChunk fusedWithScore(long chunkId, String documentName, double fusedScore) {
        FusedChunk chunk = fused(chunkId, documentName);
        chunk.addVector(1, 0.5, fusedScore);
        return chunk;
    }
}
