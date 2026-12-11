package com.zhiyuan.kb.document;

/**
 * 文档处理状态常量。
 *
 * <p>状态机：{@link #UPLOADED} → {@link #PARSING} → {@link #CHUNKED} → {@link #EMBEDDED}，
 * 任意步骤失败进入 {@link #FAILED}，FAILED 允许重新触发处理。</p>
 */
public final class DocumentStatus {

    /** 已上传，等待解析。 */
    public static final String UPLOADED = "UPLOADED";

    /** 解析/切块/向量化进行中（CAS 抢占，防止并发重复处理）。 */
    public static final String PARSING = "PARSING";

    /** 解析并切块完成，chunk 已写入 document_chunk，但向量尚未写入。 */
    public static final String CHUNKED = "CHUNKED";

    /** 切块向量已写入 document_chunk.embedding。 */
    public static final String EMBEDDED = "EMBEDDED";

    /** 处理失败，error_message 有原因，可重新解析。 */
    public static final String FAILED = "FAILED";

    private DocumentStatus() {
    }
}
