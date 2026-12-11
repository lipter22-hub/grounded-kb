package com.zhiyuan.kb.retrieval.bm25;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link Bm25Index} 单元测试：验证中文关键词排序、英文术语匹配、无命中与 limit 行为。
 */
class Bm25IndexTest {

    private static final long EVAL_CHUNK = 1L;
    private static final long DEPLOY_CHUNK = 2L;
    private static final long OTHER_CHUNK = 3L;

    private final Bm25Index index = new Bm25Index(List.of(
            new Bm25Index.Doc(EVAL_CHUNK, "评测指标：Recall@5、MRR、引用准确率。用评测集对比三种检索策略。"),
            new Bm25Index.Doc(DEPLOY_CHUNK, "部署需要设置环境变量 DB_URL 与 DASHSCOPE_API_KEY，服务端口 8080。"),
            new Bm25Index.Doc(OTHER_CHUNK, "这是一段与主题无关的说明文字，用于占位。")));

    @Test
    void search_chineseKeywords_ranksMatchingChunkFirst() {
        List<Bm25Index.Hit> hits = index.search("评测指标", 3);
        assertThat(hits).isNotEmpty();
        assertThat(hits.get(0).chunkId()).isEqualTo(EVAL_CHUNK);
        assertThat(hits).allSatisfy(hit -> assertThat(hit.score()).isPositive());
    }

    @Test
    void search_latinTerm_matchesLowerCaseToken() {
        List<Bm25Index.Hit> hits = index.search("DASHSCOPE_API_KEY", 3);
        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).chunkId()).isEqualTo(DEPLOY_CHUNK);
    }

    @Test
    void search_unrelatedQuery_returnsEmpty() {
        assertThat(index.search("zzzqqqwww", 5)).isEmpty();
    }

    @Test
    void search_respectsLimit() {
        assertThat(index.search("评测", 1)).hasSize(1);
    }

    @Test
    void emptyIndex_returnsEmpty() {
        assertThat(new Bm25Index(List.of()).search("任意查询", 5)).isEmpty();
    }
}
