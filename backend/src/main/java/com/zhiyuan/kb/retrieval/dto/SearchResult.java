package com.zhiyuan.kb.retrieval.dto;

/**
 * 一条检索结果。
 *
 * @param documentId   文档 ID
 * @param documentName 原始文件名
 * @param chunkId      切块 ID
 * @param chunkIndex   文档内切块序号
 * @param heading      切块所属标题（来自 metadata，可能为空串）
 * @param content      切块正文
 * @param vectorScore  向量余弦相似度（未命中该路时为 null）
 * @param vectorRank   向量召回名次（未命中该路时为 null）
 * @param keywordScore BM25 分数（未命中该路时为 null）
 * @param keywordRank  关键词召回名次（未命中该路时为 null）
 * @param fusedScore   RRF 融合分数（越大越相关）
 */
public record SearchResult(Long documentId,
                           String documentName,
                           Long chunkId,
                           Integer chunkIndex,
                           String heading,
                           String content,
                           Double vectorScore,
                           Integer vectorRank,
                           Double keywordScore,
                           Integer keywordRank,
                           double fusedScore) {
}
