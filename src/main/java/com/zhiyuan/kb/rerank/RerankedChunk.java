package com.zhiyuan.kb.rerank;

import com.zhiyuan.kb.retrieval.model.FusedChunk;

/**
 * Rerank 之后的候选：保留 RRF 阶段的切块信息，并补充排序分与最终名次。
 *
 * <p>{@code rerankApplied=false} 表示 Rerank 未启用或调用失败，此时排序分沿用 RRF 分数，
 * 拒答阈值判断会跳过（两种分数的量纲不可直接比较）。</p>
 */
public class RerankedChunk {

    private final FusedChunk chunk;
    private final double score;
    private final int rank;
    private final boolean rerankApplied;

    public RerankedChunk(FusedChunk chunk, double score, int rank, boolean rerankApplied) {
        this.chunk = chunk;
        this.score = score;
        this.rank = rank;
        this.rerankApplied = rerankApplied;
    }

    public FusedChunk getChunk() {
        return chunk;
    }

    /** 排序分：rerank 生效时为模型相关性分，否则为 RRF 融合分。 */
    public double getScore() {
        return score;
    }

    /** 最终名次（从 1 开始），引用编号即对应它。 */
    public int getRank() {
        return rank;
    }

    public boolean isRerankApplied() {
        return rerankApplied;
    }
}
