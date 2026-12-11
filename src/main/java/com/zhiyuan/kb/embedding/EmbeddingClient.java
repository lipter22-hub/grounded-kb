package com.zhiyuan.kb.embedding;

import java.util.List;

/**
 * 文本向量化客户端抽象。
 *
 * <p>实现负责批量调用外部模型服务；调用方只关心「文本列表进、向量列表出」，
 * 便于测试时替换为桩实现，也便于以后换模型/换供应商。</p>
 */
public interface EmbeddingClient {

    /**
     * 批量把文本转成向量，返回顺序与入参顺序一致。
     *
     * @param texts 文本列表，不能为空
     * @return 与 texts 一一对应的向量（每个长度为 {@link #dimensions()}）
     */
    List<float[]> embedAll(List<String> texts);

    /** 向量维度，用于与数据库列 vector(N) 对齐校验。 */
    int dimensions();
}
