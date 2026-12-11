package com.zhiyuan.kb.document.parser;

/**
 * 文档解析失败异常（编码无法识别、文件损坏、内容无法提取等）。
 *
 * @author zhiyuan
 */
public class DocumentParseException extends RuntimeException {

    public DocumentParseException(String message) {
        super(message);
    }

    public DocumentParseException(String message, Throwable cause) {
        super(message, cause);
    }
}
