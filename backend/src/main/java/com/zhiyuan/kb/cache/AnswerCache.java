package com.zhiyuan.kb.cache;

/**
 * 问答结果缓存抽象：Redis 实现（{@code QaCacheService}）负责击穿保护与版本失效；
 * Redis 未启用时由 {@link NoOpAnswerCache} 兜底，对调用方透明。
 */
public interface AnswerCache {

    /**
     * 按「问题 + 历史上下文 + topK」查缓存；未命中或不可用时返回 {@code null}。
     */
    CachedAnswer get(String question, String historyPrompt, int topK);

    /**
     * 写入缓存（含拒答结果，TTL 由实现决定）。
     */
    void put(String question, String historyPrompt, int topK, CachedAnswer answer);

    /**
     * 文档索引内容变化后递增缓存版本，旧版本条目自然失效（避免全量扫描删除）。
     */
    void bumpVersion();
}
