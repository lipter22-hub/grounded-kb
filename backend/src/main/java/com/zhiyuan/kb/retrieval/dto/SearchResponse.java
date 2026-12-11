package com.zhiyuan.kb.retrieval.dto;

import java.util.List;

/**
 * 检索响应。
 *
 * @param query   实际执行的查询文本（已 trim）
 * @param results 融合后的检索结果
 */
public record SearchResponse(String query, List<SearchResult> results) {
}
