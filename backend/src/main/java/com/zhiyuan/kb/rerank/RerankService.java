package com.zhiyuan.kb.rerank;

import com.zhiyuan.kb.config.RerankProperties;
import com.zhiyuan.kb.retrieval.model.FusedChunk;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * 精排服务：对 RRF 融合结果做 rerank，把「粗排候选」压到「最终引用条数」。
 *
 * <p>设计成可降级：Rerank 未启用或调用失败时，保留 RRF 顺序继续回答，
 * 保证外部排序服务抖动不会导致整个问答不可用。</p>
 */
@Service
public class RerankService {

    private static final Logger log = LoggerFactory.getLogger(RerankService.class);

    private final ObjectProvider<RerankClient> rerankClientProvider;
    private final RerankProperties rerankProperties;

    public RerankService(ObjectProvider<RerankClient> rerankClientProvider,
                         RerankProperties rerankProperties) {
        this.rerankClientProvider = rerankClientProvider;
        this.rerankProperties = rerankProperties;
    }

    /**
     * 对融合候选做精排。
     *
     * @param query      用户查询
     * @param candidates RRF 融合后的候选（按融合分降序）
     * @param topN       最终保留条数；非正数时取 app.rerank.top-n
     * @return 精排结果；Rerank 不可用时为 RRF 顺序的透传结果
     */
    public List<RerankedChunk> rerank(String query, List<FusedChunk> candidates, int topN) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        int limit = topN > 0 ? topN : rerankProperties.getTopN();
        limit = Math.max(1, Math.min(limit, candidates.size()));
        RerankClient client = rerankClientProvider.getIfAvailable();
        if (client == null) {
            log.debug("Rerank 未启用，回退到 RRF 顺序");
            return passthrough(candidates, limit);
        }
        List<String> documents = candidates.stream().map(FusedChunk::getContent).toList();
        try {
            List<RerankHit> hits = client.rerank(query, documents, limit);
            if (hits == null || hits.isEmpty()) {
                log.warn("Rerank 返回空结果，回退到 RRF 顺序");
                return passthrough(candidates, limit);
            }
            return toReranked(candidates, hits, limit);
        } catch (RerankException e) {
            log.warn("Rerank 调用失败，降级为 RRF 顺序：{}", e.getMessage());
            return passthrough(candidates, limit);
        }
    }

    private static List<RerankedChunk> toReranked(List<FusedChunk> candidates, List<RerankHit> hits, int limit) {
        List<RerankedChunk> ranked = new ArrayList<>();
        int rank = 1;
        for (RerankHit hit : hits) {
            if (rank > limit) {
                break;
            }
            if (hit.index() < 0 || hit.index() >= candidates.size()) {
                continue;
            }
            ranked.add(new RerankedChunk(candidates.get(hit.index()), hit.score(), rank++, true));
        }
        return List.copyOf(ranked);
    }

    private static List<RerankedChunk> passthrough(List<FusedChunk> candidates, int limit) {
        List<RerankedChunk> ranked = new ArrayList<>();
        int rank = 1;
        for (FusedChunk chunk : candidates) {
            if (rank > limit) {
                break;
            }
            ranked.add(new RerankedChunk(chunk, chunk.getFusedScore(), rank++, false));
        }
        return List.copyOf(ranked);
    }
}
