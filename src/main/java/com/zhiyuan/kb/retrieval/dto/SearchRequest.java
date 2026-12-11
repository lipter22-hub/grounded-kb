package com.zhiyuan.kb.retrieval.dto;

/**
 * 检索请求参数。
 *
 * @param query      查询文本（必填，最多 500 字）
 * @param topK       返回条数，默认 5，范围 1~20
 * @param candidates 每一路召回候选数，默认 20，范围 1~100
 */
public record SearchRequest(String query, Integer topK, Integer candidates) {
}
