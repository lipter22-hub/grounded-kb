package com.zhiyuan.kb.document.chunk;

/**
 * 切块结果：一个可以拿去检索的最小文本单元。
 *
 * <p>和 {@link com.zhiyuan.kb.document.parser.ParsedBlock} 的区别：</p>
 * <ul>
 *   <li>ParsedBlock 是"原文的一段"，粒度由文件结构决定（一个 Word 段落、一页 PDF）；</li>
 *   <li>ChunkDraft 是"切好的一刀"，粒度由检索策略决定（约 500 字，块间重叠 50 字）。</li>
 * </ul>
 *
 * <p>page 和 heading 从解析结果原样继承，后续写库时作为 chunk 的定位信息，方便前端引用原文。</p>
 *
 * @param content    切块后的文本
 * @param page       所在页码（PDF 才有，其他格式为 null）
 * @param heading    所属标题（没有标题结构的文档为 null）
 * @param tokenCount 粗略 token 数（用于控制喂给大模型的上下文长度）
 * @author zhiyuan
 */
public record ChunkDraft(String content, Integer page, String heading, int tokenCount) {
}
