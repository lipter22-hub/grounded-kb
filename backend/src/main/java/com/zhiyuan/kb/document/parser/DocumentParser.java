package com.zhiyuan.kb.document.parser;

import java.util.List;

/**
 * 文档解析器：把文件字节解析成一段一段的文本块。
 *
 * <p>实现类只负责"字节 → 文本块"，不查数据库、不访问对象存储。</p>
 *
 * @author zhiyuan
 */
public interface DocumentParser {

    /**
     * 是否支持该扩展名。
     *
     * @param extension 小写扩展名，如 "txt"、"md"，不含点
     */
    boolean supports(String extension);

    /**
     * 解析文件内容。
     *
     * @param content   文件字节
     * @param extension 文件扩展名，如 "txt"、"md"，用于区分格式
     * @return 文本块列表；空文件返回空列表
     * @throws DocumentParseException 编码无法识别或内容损坏
     */
    List<ParsedBlock> parse(byte[] content, String extension);
}
