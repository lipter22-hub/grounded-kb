package com.zhiyuan.kb.document.parser;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.junit.jupiter.api.Test;

/**
 * {@link DocxDocumentParser} 单元测试：用 POI 现场生成 docx，不依赖外部文件。
 */
class DocxDocumentParserTest {

    private final DocxDocumentParser parser = new DocxDocumentParser();

    @Test
    void parsesParagraphsAndHeadingMetadata() throws Exception {
        byte[] docx = buildDocx();

        List<ParsedBlock> blocks = parser.parse(docx, "docx");

        assertThat(blocks).hasSize(4);
        // 第 1 块：标题本身
        assertThat(blocks.get(0).text()).isEqualTo("项目背景");
        assertThat(blocks.get(0).heading()).isEqualTo("项目背景");
        // 第 2、3 块：正文段落，继承标题
        assertThat(blocks.get(1).text()).contains("知识库问答");
        assertThat(blocks.get(1).heading()).isEqualTo("项目背景");
        assertThat(blocks.get(2).text()).contains("上传文档");
        assertThat(blocks.get(2).heading()).isEqualTo("项目背景");
        // 第 4 块：表格按行展开
        assertThat(blocks.get(3).text()).isEqualTo("名称 | 知源");
        assertThat(blocks.get(3).heading()).isEqualTo("项目背景");
    }

    @Test
    void emptyContentReturnsEmptyList() {
        assertThat(parser.parse(null, "docx")).isEmpty();
        assertThat(parser.parse(new byte[0], "docx")).isEmpty();
    }

    @Test
    void wrapsBrokenFileAsDocumentParseException() {
        byte[] notDocx = "这不是一个 Word 文件".getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> parser.parse(notDocx, "docx"))
                .isInstanceOf(DocumentParseException.class)
                .hasMessageContaining("Word");
    }

    @Test
    void supportsOnlyDocxExtension() {
        assertThat(parser.supports("docx")).isTrue();
        assertThat(parser.supports("DOCX")).isTrue();
        assertThat(parser.supports("doc")).isFalse();
        assertThat(parser.supports(null)).isFalse();
    }

    /** 生成测试用 docx：一个标题 + 两个正文段落 + 一个一行两列的表格。 */
    private static byte[] buildDocx() throws IOException {
        try (XWPFDocument document = new XWPFDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XWPFParagraph heading = document.createParagraph();
            heading.setStyle("Heading1");
            heading.createRun().setText("项目背景");

            XWPFParagraph first = document.createParagraph();
            first.createRun().setText("知源是一个知识库问答项目。");

            XWPFParagraph second = document.createParagraph();
            second.createRun().setText("它支持上传文档并回答问题。");

            XWPFTable table = document.createTable(1, 2);
            table.getRow(0).getCell(0).setText("名称");
            table.getRow(0).getCell(1).setText("知源");

            document.write(out);
            return out.toByteArray();
        }
    }
}
