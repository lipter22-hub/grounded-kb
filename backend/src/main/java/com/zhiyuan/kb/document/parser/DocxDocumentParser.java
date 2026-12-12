package com.zhiyuan.kb.document.parser;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFStyle;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Word（.docx）解析器：用 Apache POI 读出段落与表格。
 *
 * <p>规则：</p>
 * <ul>
 *   <li>正文一个段落 = 一个 {@link ParsedBlock}，空段落跳过；</li>
 *   <li>标题段落（样式名为 Heading N / 标题 N）自身也成一个块，并作为后续块
 *       的 {@code heading} 标签，直到遇到下一个标题；</li>
 *   <li>整张表格 = 一个块：表内每行拼成“单元格 | 单元格”，行与行之间用换行连接；</li>
 *   <li>只支持 .docx（老格式 .doc 需要另外的解析库，不在本项目范围）。</li>
 * </ul>
 *
 * @author zhiyuan
 */
@Component
public class DocxDocumentParser implements DocumentParser {

    private static final Logger log = LoggerFactory.getLogger(DocxDocumentParser.class);

    /** 单元格之间的连接符。 */
    private static final String CELL_SEPARATOR = " | ";

    @Override
    public boolean supports(String extension) {
        // 检查扩展名是否为 docx IgnoreCase 转换为小写
        return "docx".equalsIgnoreCase(extension);
    }

    @Override
    public List<ParsedBlock> parse(byte[] content, String extension) {
        if (content == null || content.length == 0) {
            return List.of();
        }
        // XWPFDocument 从字节数组读取整个 docx（本质是 zip），用完必须 close
        try (XWPFDocument document = new XWPFDocument(new ByteArrayInputStream(content))) {
            List<ParsedBlock> blocks = new ArrayList<>();
            String currentHeading = null; // 当前章节标题

            int paragraphCount = 0;
            // 遍历word文档里面的内容
            for (IBodyElement element : document.getBodyElements()) {
                if (element instanceof XWPFParagraph paragraph) {
                    paragraphCount++;
                    String text = paragraph.getText();
                    if (text == null || text.isBlank()) {
                        continue;
                    }
                    // 去除首尾空白符
                    String trimmed = text.strip();
                    if (isHeading(paragraph, document)) {
                        // 标题：先更新"当前标题"，标题文字本身也作为正文块保留
                        currentHeading = trimmed;
                    }
                    blocks.add(new ParsedBlock(trimmed, null, currentHeading));
                } else if (element instanceof XWPFTable table) {
                    // 表格：整张表作为一个块；每行内单元格用 " | " 连接，行与行用换行连接
                    List<String> rows = extractTableRows(table);
                    if (!rows.isEmpty()) {
                        blocks.add(new ParsedBlock(String.join("\n", rows), null, currentHeading));
                    }
                }
            }
            log.info("DOCX 解析完成 段落数={}, 块数={}", paragraphCount, blocks.size());
            return blocks;
        } catch (IOException | RuntimeException e) {
            // 不是合法 docx（例如把 .doc 改名成 .docx）会在这里被拦住
            throw new DocumentParseException("Word 文件解析失败，请确认文件是有效的 .docx", e);
        }
    }

    /**
     * 判断段落是否为标题。
     *
     * <p>Word 的样式在中文环境里样式 ID 可能是 "1"，但样式名仍是 "标题 1"，
     * 所以优先看样式名，其次看样式 ID 里是否包含 heading。</p>
     */
    private static boolean isHeading(XWPFParagraph paragraph, XWPFDocument document) {
        String styleId = paragraph.getStyle();
        if (styleId == null || styleId.isBlank()) {
            return false;
        }
        XWPFStyle style = document.getStyles() == null ? null : document.getStyles().getStyle(styleId);
        String styleName = style == null || style.getName() == null ? "" : style.getName();
        String probe = (styleName + " " + styleId).toLowerCase(Locale.ROOT);
        return probe.contains("heading") || probe.contains("标题");
    }

    /** 表格 → 每行一个字符串，单元格用 " | " 连接。 */
    private static List<String> extractTableRows(XWPFTable table) {
        List<String> rows = new ArrayList<>();
        for (XWPFTableRow row : table.getRows()) {
            List<String> cells = new ArrayList<>();
            for (XWPFTableCell cell : row.getTableCells()) {
                cells.add(cell.getText().replace('\n', ' ').strip());
            }
            String line = String.join(CELL_SEPARATOR, cells).strip();
            if (!line.isBlank()) {
                rows.add(line);
            }
        }
        return rows;
    }
}
