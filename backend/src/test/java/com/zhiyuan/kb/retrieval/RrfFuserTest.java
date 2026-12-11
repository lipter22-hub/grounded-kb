package com.zhiyuan.kb.retrieval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zhiyuan.kb.retrieval.model.FusedChunk;
import com.zhiyuan.kb.retrieval.model.RetrievedChunk;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link RrfFuser} 单元测试：验证名次融合顺序、去重、topK 与参数校验。
 */
class RrfFuserTest {

    private final RrfFuser fuser = new RrfFuser();

    @Test
    void fuse_combinesRanksAndKeepsSingleEntryPerChunk() {
        List<FusedChunk> fused = fuser.fuse(
                List.of(chunk(1, 1, 0.9), chunk(2, 2, 0.8), chunk(3, 3, 0.7)),
                List.of(chunk(2, 1, 5.0), chunk(4, 2, 2.0)),
                10);

        // chunk 2 被两路同时命中，RRF 分数最高：1/62 + 1/61
        assertThat(fused).extracting(FusedChunk::getChunkId).containsExactly(2L, 1L, 4L, 3L);
        FusedChunk top = fused.get(0);
        assertThat(top.getVectorRank()).isEqualTo(2);
        assertThat(top.getKeywordRank()).isEqualTo(1);
        assertThat(top.getVectorScore()).isEqualTo(0.8);
        assertThat(top.getKeywordScore()).isEqualTo(5.0);
        assertThat(fused.get(1).getKeywordRank()).isNull();
    }

    @Test
    void fuse_appliesTopK() {
        List<FusedChunk> fused = fuser.fuse(
                List.of(chunk(1, 1, 1.0), chunk(2, 2, 0.9)),
                List.of(chunk(2, 1, 9.0)),
                1);

        assertThat(fused).hasSize(1);
        assertThat(fused.get(0).getChunkId()).isEqualTo(2);
    }

    @Test
    void fuse_emptyInputs_returnsEmpty() {
        assertThat(fuser.fuse(List.of(), List.of(), 5)).isEmpty();
    }

    @Test
    void fuse_rejectsNonPositiveK() {
        assertThatThrownBy(() -> fuser.fuse(List.of(), List.of(), 5, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static RetrievedChunk chunk(long id, int rank, double score) {
        RetrievedChunk chunk = new RetrievedChunk();
        chunk.setChunkId(id);
        chunk.setDocumentId(id);
        chunk.setDocumentName("doc-" + id + ".md");
        chunk.setChunkIndex(0);
        chunk.setContent("content-" + id);
        chunk.setScore(score);
        chunk.setRank(rank);
        return chunk;
    }
}
