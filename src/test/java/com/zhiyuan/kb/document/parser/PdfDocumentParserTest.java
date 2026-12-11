package com.zhiyuan.kb.document.parser;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;

/**
 * {@link PdfDocumentParser} 单元测试：用 PDFBox 现场生成 PDF，不依赖外部文件。
 */
class PdfDocumentParserTest {

    private final PdfDocumentParser parser = new PdfDocumentParser();

    @Test
    void parsesPdfPagesWithPageNumbers() throws Exception {
        byte[] pdf = buildPdf("Hello page one", "Hello page two");

        List<ParsedBlock> blocks = parser.parse(pdf, "pdf");

        assertThat(blocks).hasSize(2);
        assertThat(blocks.get(0).text()).contains("Hello page one");
        assertThat(blocks.get(0).page()).isEqualTo(1);
        assertThat(blocks.get(0).heading()).isNull();
        assertThat(blocks.get(1).text()).contains("Hello page two");
        assertThat(blocks.get(1).page()).isEqualTo(2);
    }

    @Test
    void skipsBlankPages() throws Exception {
        byte[] pdf = buildPdf(null, "Only page two has text");

        List<ParsedBlock> blocks = parser.parse(pdf, "pdf");

        assertThat(blocks).hasSize(1);
        assertThat(blocks.get(0).text()).contains("Only page two has text");
        assertThat(blocks.get(0).page()).isEqualTo(2);
    }

    @Test
    void wrapsBrokenFileAsDocumentParseException() {
        byte[] notPdf = "这不是一个 PDF".getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> parser.parse(notPdf, "pdf"))
                .isInstanceOf(DocumentParseException.class)
                .hasMessageContaining("PDF");
    }

    @Test
    void supportsOnlyPdfExtension() {
        assertThat(parser.supports("pdf")).isTrue();
        assertThat(parser.supports("PDF")).isTrue();
        assertThat(parser.supports("txt")).isFalse();
        assertThat(parser.supports(null)).isFalse();
    }

    /**
     * 生成测试用 PDF：每个元素一页；元素为 null 表示空白页。
     */
    private static byte[] buildPdf(String... pageTexts) throws IOException {
        try (PDDocument document = new PDDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (String pageText : pageTexts) {
                PDPage page = new PDPage();
                document.addPage(page);
                if (pageText == null) {
                    continue;
                }
                try (PDPageContentStream contentStream = new PDPageContentStream(document, page)) {
                    contentStream.beginText();
                    contentStream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    contentStream.newLineAtOffset(72, 700);
                    contentStream.showText(pageText);
                    contentStream.endText();
                }
            }
            document.save(out);
            return out.toByteArray();
        }
    }
}
