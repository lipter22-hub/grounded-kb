package com.zhiyuan.kb.retrieval.tokenizer;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link CjkTokenizer} 单元测试：验证中文单字+二元组、英文小写整词与去重行为。
 */
class CjkTokenizerTest {

    @Test
    void tokenize_chineseText_producesUnigramsAndBigrams() {
        List<String> tokens = CjkTokenizer.tokenize("知源知识库");
        assertThat(tokens).containsExactly(
                "知", "知源", "源", "源知", "知", "知识", "识", "识库", "库");
    }

    @Test
    void tokenize_mixedText_lowercasesLatinAndSplitsAtPunctuation() {
        List<String> tokens = CjkTokenizer.tokenize("Recall@k 怎么算");
        assertThat(tokens).contains("recall", "k", "怎么", "么算");
        assertThat(tokens).doesNotContain("Recall", "@");
    }

    @Test
    void tokenize_nullOrBlank_returnsEmpty() {
        assertThat(CjkTokenizer.tokenize(null)).isEmpty();
        assertThat(CjkTokenizer.tokenize("   ")).isEmpty();
    }

    @Test
    void distinctTokens_removesDuplicatesButKeepsOrder() {
        assertThat(CjkTokenizer.distinctTokens("指标 指标")).containsExactly("指", "指标", "标");
    }
}
