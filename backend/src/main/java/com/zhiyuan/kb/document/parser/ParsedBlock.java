package com.zhiyuan.kb.document.parser;

/**
 * 解析产物：一个文本块。
 *
 * @param text    块内的正文文字（不含 Markdown 标题标记）
 * @param page    页码，从 1 开始；纯文本没有页，为 null
 * @param heading 所属标题（Markdown 的 # 标题或 Word 标题样式）；没有标题为 null
 * @author zhiyuan
 */
public record ParsedBlock(String text, Integer page, String heading) {
}
