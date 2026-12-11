package com.zhiyuan.kb.document.parser;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * 纯文本解析器：支持 .txt 和 .md。
 *
 * <p>规则：</p>
 * <ol>
 *   <li>优先按 UTF-8 严格解码，失败回退 GB18030（Windows 记事本常见编码）；</li>
 *   <li>按空行分段，一段 = 一个 {@link ParsedBlock}；</li>
 *   <li>Markdown 的一级到六级标题只作为 {@code heading} 元数据，标题行本身不进正文；</li>
 *   <li>去掉 UTF-8 BOM；空文件返回空列表。</li>
 * </ol>
 *
 * @author zhiyuan
 */
@Component
public class TextDocumentParser implements DocumentParser {

    private static final Charset GB18030 = Charset.forName("GB18030");

    /** Markdown 标题：最多 3 个空格缩进 + 1~6 个 # + 空格 + 标题内容。 */
    private static final Pattern MARKDOWN_HEADING = Pattern.compile("^\\s{0,3}(#{1,6})\\s+(.+?)\\s*$");

    private static final String BOM = "\uFEFF";

    @Override
    public boolean supports(String extension) {
        if (extension == null) {
            return false;
        }
        // 把大写转小写
        String normalized = extension.toLowerCase(Locale.ROOT);
        return "txt".equals(normalized) || "md".equals(normalized);
    }

    @Override
    public List<ParsedBlock> parse(byte[] content, String extension) {
        if (content == null || content.length == 0) {
            return List.of();
        }
        // 判断是不是 Markdown 文件
        boolean markdown = "md".equalsIgnoreCase(extension);
        // 字节 → 字符串
        String text = decode(content);
        if (text.startsWith(BOM)) {
            text = text.substring(BOM.length());
        }
        // 把换行符统一换成/n
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');

        List<ParsedBlock> blocks = new ArrayList<>();
        StringBuilder paragraph = new StringBuilder();
        String currentHeading = null;
        for (String line : normalized.split("\n", -1)) {
            if (markdown) {
                Matcher matcher = MARKDOWN_HEADING.matcher(line);
                if (matcher.matches()) {
                    flush(blocks, paragraph, currentHeading);
                    currentHeading = matcher.group(2).trim();
                    continue;
                }
            }
            if (line.isBlank()) {
                flush(blocks, paragraph, currentHeading);
            } else {
                if (paragraph.length() > 0) {
                    paragraph.append('\n');
                }
                paragraph.append(line.strip());
            }
        }
        flush(blocks, paragraph, currentHeading);
        return blocks;
    }

    /** 把当前累积的段落输出为一个块，并清空缓冲区。 */
    private static void flush(List<ParsedBlock> blocks, StringBuilder paragraph, String heading) {
        if (paragraph.length() == 0) {
            return;
        }
        String text = paragraph.toString().strip();
        paragraph.setLength(0);
        if (!text.isEmpty()) {
            blocks.add(new ParsedBlock(text, null, heading));
        }
    }

    /** 严格 UTF-8 解码，失败回退 GB18030。 */
    private static String decode(byte[] content) {
        try {
            return strictDecode(content, StandardCharsets.UTF_8);
        } catch (CharacterCodingException e) {
            try {
                return strictDecode(content, GB18030);
            } catch (CharacterCodingException ex) {
                throw new DocumentParseException("文件编码无法识别，请使用 UTF-8 或 GB18030 编码", ex);
            }
        }
    }

    private static String strictDecode(byte[] content, Charset charset) throws CharacterCodingException {
        CharsetDecoder decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        CharBuffer chars = decoder.decode(ByteBuffer.wrap(content));
        return chars.toString();
    }
}
