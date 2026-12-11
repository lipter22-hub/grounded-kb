package com.zhiyuan.kb.retrieval;

import com.zhiyuan.kb.retrieval.model.FusedChunk;
import com.zhiyuan.kb.retrieval.model.RetrievedChunk;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * RRF（Reciprocal Rank Fusion）融合：{@code score = Σ 1 / (k + rank)}，默认 k = 60。
 *
 * <p>为什么用名次而不是原始分数：余弦相似度（0~1）与 BM25 分数（无上界）量纲不同，
 * 直接加权需要调参且对分数分布敏感；名次融合更稳定，也是业界常用做法。</p>
 */
@Component
public class RrfFuser {

    /** RRF 默认平滑常数（经验值 60）。 */
    public static final int DEFAULT_K = 60;

    /**
     * 用默认 k 融合两路召回。
     *
     * @param vectorHits  向量召回结果（按名次升序）
     * @param keywordHits 关键词召回结果（按名次升序）
     * @param topK        最终返回条数
     * @return 融合后按分数降序的结果
     */
    public List<FusedChunk> fuse(List<RetrievedChunk> vectorHits, List<RetrievedChunk> keywordHits, int topK) {
        return fuse(vectorHits, keywordHits, topK, DEFAULT_K);
    }

    /**
     * 融合两路召回。
     *
     * @param vectorHits  向量召回结果
     * @param keywordHits 关键词召回结果
     * @param topK        最终返回条数
     * @param k           RRF 平滑常数，必须为正数
     * @return 融合后按分数降序的结果；同一个 chunk 只出现一次
     */
    public List<FusedChunk> fuse(List<RetrievedChunk> vectorHits, List<RetrievedChunk> keywordHits,
                                 int topK, int k) {
        if (k <= 0) {
            throw new IllegalArgumentException("RRF 常数 k 必须为正数");
        }
        if (topK <= 0) {
            return List.of();
        }
        Map<Long, FusedChunk> merged = new LinkedHashMap<>();
        addAll(merged, vectorHits, true, k);
        addAll(merged, keywordHits, false, k);
        List<FusedChunk> fused = new ArrayList<>(merged.values());
        fused.sort(Comparator.comparingDouble(FusedChunk::getFusedScore).reversed()
                .thenComparing(FusedChunk::getChunkId));
        if (fused.size() > topK) {
            fused = new ArrayList<>(fused.subList(0, topK));
        }
        return List.copyOf(fused);
    }

    private static void addAll(Map<Long, FusedChunk> merged, List<RetrievedChunk> hits,
                               boolean vector, int k) {
        if (hits == null) {
            return;
        }
        for (RetrievedChunk hit : hits) {
            if (hit == null || hit.getChunkId() == null) {
                continue;
            }
            FusedChunk chunk = merged.computeIfAbsent(hit.getChunkId(), id -> new FusedChunk(hit));
            double contribution = 1.0 / (k + hit.getRank());
            if (vector) {
                chunk.addVector(hit.getRank(), hit.getScore(), contribution);
            } else {
                chunk.addKeyword(hit.getRank(), hit.getScore(), contribution);
            }
        }
    }
}
