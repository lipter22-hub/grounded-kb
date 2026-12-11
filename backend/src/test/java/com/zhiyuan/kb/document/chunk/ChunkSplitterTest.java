package com.zhiyuan.kb.document.chunk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zhiyuan.kb.document.parser.ParsedBlock;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link ChunkSplitter} 单元测试。
 *
 * <p>用很小的窗口参数（max=20/overlap=5/min=3）构造确定性的场景，
 * 断言里写清楚"每个块应该长什么样"，方便对照理解算法。</p>
 */
class ChunkSplitterTest {

    private final TokenEstimator estimator = new TokenEstimator();

    @Test
    void shortTextBecomesSingleChunk() {
        ChunkSplitter splitter = new ChunkSplitter(100, 10, 5, estimator);

        List<ChunkDraft> chunks = splitter.split(List.of(new ParsedBlock("一句话的内容。", 1, "标题A")));

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).content()).isEqualTo("一句话的内容。");
        assertThat(chunks.get(0).page()).isEqualTo(1);
        assertThat(chunks.get(0).heading()).isEqualTo("标题A");
        assertThat(chunks.get(0).tokenCount()).isPositive();
    }

    @Test
    void mergesConsecutiveBlocksWithSameSection() {
        ChunkSplitter splitter = new ChunkSplitter(100, 10, 5, estimator);

        List<ChunkDraft> chunks = splitter.split(List.of(
                new ParsedBlock("第一段内容。", 1, "标题A"),
                new ParsedBlock("第二段内容。", 1, "标题A")));

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).content()).contains("第一段内容。").contains("第二段内容。");
    }

    @Test
    void differentHeadingStartsNewChunk() {
        ChunkSplitter splitter = new ChunkSplitter(100, 10, 5, estimator);

        List<ChunkDraft> chunks = splitter.split(List.of(
                new ParsedBlock("第一段内容。", 1, "标题A"),
                new ParsedBlock("第二段内容。", 1, "标题B")));

        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0).heading()).isEqualTo("标题A");
        assertThat(chunks.get(1).heading()).isEqualTo("标题B");
    }

    @Test
    void splitsLongTextAtSentenceBoundaryWithOverlap() {
        // maxChars=20, overlap=5, minChars=3；5 句各 5 个字符（含句号），共 25 字
        ChunkSplitter splitter = new ChunkSplitter(20, 5, 3, estimator);

        List<ChunkDraft> chunks = splitter.split(List.of(
                new ParsedBlock("AAAA。BBBB。CCCC。DDDD。EEEE。", 1, null)));

        assertThat(chunks).hasSize(2);
        // 第 1 块硬窗口到 20 字，正好落在第 4 个句号后面，所以是 4 句 20 字
        assertThat(chunks.get(0).content()).isEqualTo("AAAA。BBBB。CCCC。DDDD。");
        // 第 2 块从第 1 块结尾往前 5 字处开始，所以开头保留了 "DDDD。" 这段重叠内容
        assertThat(chunks.get(1).content()).isEqualTo("DDDD。EEEE。");
        assertThat(chunks.get(0).content()).endsWith("。");
        assertThat(chunks.get(1).content()).startsWith("DDDD。");
    }

    @Test
    void respectsMaxCharsWhenNoSentenceEndingExists() {
        ChunkSplitter splitter = new ChunkSplitter(20, 5, 3, estimator);
        String text = "A".repeat(50); // 没有任何句末标点，只能硬切

        List<ChunkDraft> chunks = splitter.split(List.of(new ParsedBlock(text, 1, null)));

        assertThat(chunks).isNotEmpty();
        assertThat(chunks).allSatisfy(chunk ->
                assertThat(chunk.content().length()).isLessThanOrEqualTo(20));
    }

    @Test
    void emptyOrBlankInputReturnsEmptyList() {
        ChunkSplitter splitter = new ChunkSplitter(20, 5, 3, estimator);

        assertThat(splitter.split(null)).isEmpty();
        assertThat(splitter.split(List.of())).isEmpty();
        assertThat(splitter.split(List.of(new ParsedBlock("   ", 1, null)))).isEmpty();
    }

    @Test
    void rejectsIllegalConfiguration() {
        assertThatThrownBy(() -> new ChunkSplitter(0, 0, 0, estimator))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-chars");
        assertThatThrownBy(() -> new ChunkSplitter(10, 10, 3, estimator))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("overlap-chars");
        assertThatThrownBy(() -> new ChunkSplitter(10, 2, 20, estimator))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("min-chars");
    }
}
