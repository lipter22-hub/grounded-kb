package com.zhiyuan.kb.document.parser;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link TextDocumentParser} 单元测试：不启动 Spring、不连数据库。
 */
class TextDocumentParserTest {

    private final TextDocumentParser parser = new TextDocumentParser();

    @Test
    void parsesPlainTextIntoParagraphs() {
        byte[] content = "第一段\n\n第二段\n".getBytes(StandardCharsets.UTF_8);

        List<ParsedBlock> blocks = parser.parse(content, "txt");

        assertThat(blocks).hasSize(2);
        assertThat(blocks.get(0).text()).isEqualTo("第一段");
        assertThat(blocks.get(0).page()).isNull();
        assertThat(blocks.get(0).heading()).isNull();
        assertThat(blocks.get(1).text()).isEqualTo("第二段");
    }

    @Test
    void parsesMarkdownHeadingsAsMetadata() {
        byte[] content = "# 标题\n\n正文一\n\n## 小节\n\n正文二\n".getBytes(StandardCharsets.UTF_8);

        List<ParsedBlock> blocks = parser.parse(content, "md");

        assertThat(blocks).hasSize(2);
        assertThat(blocks.get(0).text()).isEqualTo("正文一");
        assertThat(blocks.get(0).heading()).isEqualTo("标题");
        assertThat(blocks.get(0).page()).isNull();
        assertThat(blocks.get(1).text()).isEqualTo("正文二");
        assertThat(blocks.get(1).heading()).isEqualTo("小节");
    }

    @Test
    void returnsEmptyListForBlankContent() {
        assertThat(parser.parse(new byte[0], "txt")).isEmpty();
        assertThat(parser.parse("\n\n   \n".getBytes(StandardCharsets.UTF_8), "md")).isEmpty();
    }

    @Test
    void fallsBackToGb18030ForNonUtf8Text() {
        byte[] content = "中文测试".getBytes(Charset.forName("GB18030"));

        List<ParsedBlock> blocks = parser.parse(content, "txt");

        assertThat(blocks).hasSize(1);
        assertThat(blocks.get(0).text()).isEqualTo("中文测试");
    }

    @Test
    void supportsTextAndMarkdownExtensionsOnly() {
        assertThat(parser.supports("txt")).isTrue();
        assertThat(parser.supports("MD")).isTrue();
        assertThat(parser.supports("pdf")).isFalse();
        assertThat(parser.supports(null)).isFalse();
    }
}
