package com.zhiyuan.kb.rerank;

import java.util.List;

/**
 * 文本排序（Rerank）客户端：把查询与候选文档一起交给模型，输出按相关度降序的候选下标。
 *
 * <p>与向量召回的区别：向量召回是「查询向量 vs 文档向量」的独立打分，
 * Rerank 是「查询 + 文档」一起过模型，精度更高但更慢，所以只用于对粗排结果再精排。</p>
 */
public interface RerankClient {

    /**
     * 对候选文档做相关性排序。
     *
     * @param query     用户查询
     * @param documents 候选文档文本（与下标一一对应）
     * @param topN      最多返回条数
     * @return 按相关度降序的命中列表；没有候选时返回空列表
     */
    List<RerankHit> rerank(String query, List<String> documents, int topN);
}
