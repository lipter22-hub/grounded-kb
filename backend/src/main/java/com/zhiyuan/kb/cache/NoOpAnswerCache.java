package com.zhiyuan.kb.cache;

/**
 * 不启用 Redis 时的空缓存实现：所有查询都未命中，写入与版本递增都是无操作。
 */
public class NoOpAnswerCache implements AnswerCache {

    @Override
    public CachedAnswer get(String question, String historyPrompt, int topK) {
        return null;
    }

    @Override
    public void put(String question, String historyPrompt, int topK, CachedAnswer answer) {
        // 不缓存
    }

    @Override
    public void bumpVersion() {
        // 无版本可递增
    }
}
