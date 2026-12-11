package com.zhiyuan.kb.rerank;

/**
 * 一条 Rerank 命中结果。
 *
 * @param index 原候选文档列表中的下标（从 0 开始）
 * @param score 相关性分数（越大越相关）
 */
public record RerankHit(int index, double score) {
}
