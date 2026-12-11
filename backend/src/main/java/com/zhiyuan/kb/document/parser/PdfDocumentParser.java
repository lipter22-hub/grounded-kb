package com.zhiyuan.kb.document.parser;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * PDF 解析器：用 PDFBox 按页提取文字，一页 = 一个 {@link ParsedBlock}。
 *
 * <p>说明：</p>
 * <ul>
 *   <li>页码从 1 开始，写入 {@code page} 字段；</li>
 *   <li>空页（没有文字）直接跳过，不生成块；</li>
 *   <li>不支持扫描版 PDF（图片型 PDF 需要 OCR，不在本项目范围）；</li>
 *   <li>加密 PDF 无法打开，统一转成 {@link DocumentParseException}。</li>
 * </ul>
 *
 * @author zhiyuan
 */
@Component
public class PdfDocumentParser implements DocumentParser {

    private static final Logger log = LoggerFactory.getLogger(PdfDocumentParser.class);

    @Override
    public boolean supports(String extension) {
        return "pdf".equalsIgnoreCase(extension);
    }

    @Override
    public List<ParsedBlock> parse(byte[] content, String extension) {
        if (content == null || content.length == 0) {
            return List.of();
        }
        // try-with-resources：解析完自动关闭 PDF 文档，释放内存
        try (PDDocument document = Loader.loadPDF(content)) {
            List<ParsedBlock> blocks = new ArrayList<>();
            int pageCount = document.getNumberOfPages();
            PDFTextStripper stripper = new PDFTextStripper();
            // 按内容位置排序再抽取，避免多栏排版时文字顺序错乱
            stripper.setSortByPosition(true);
            for (int page = 1; page <= pageCount; page++) {
                // PDFTextStripper 的页码范围是左闭右闭
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                String pageText = stripper.getText(document);
                if (pageText == null) {
                    continue;
                }
                String cleaned = clean(pageText);
                if (!cleaned.isEmpty()) {
                    blocks.add(new ParsedBlock(cleaned, page, null));
                }
            }
            log.info("PDF 解析完成 总页数={}, 有效页数={}", pageCount, blocks.size());
            return blocks;
        } catch (IOException e) {
            // 文件损坏、不是合法 PDF、需要密码等都会走到这里
            throw new DocumentParseException("PDF 文件解析失败，请确认文件未损坏、未加密", e);
        }
    }

    /** 清洗文字：去掉空字符、统一换行符、去掉首尾空白。 */
    private static String clean(String text) {
        return text.replace("\u0000", "")
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .strip();
    }
}
