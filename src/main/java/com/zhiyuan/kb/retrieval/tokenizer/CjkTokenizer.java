package com.zhiyuan.kb.retrieval.tokenizer;

import java.util.ArrayList;
import java.util.List;

/**
 * 轻量中文友好分词：CJK 连续段输出「单字 + 相邻二元组」，字母/数字连续段输出小写整词。
 *
 * <p>为什么不用 PostgreSQL 全文检索：它按空格切词，中文没有空格，整段会变成一个 token；
 * 这里用「单字 + 二元组」近似分词，既能让中文关键词被召回，也能让英文术语（如 Recall@k）按词匹配。
 * 生产规模下应换成 zhparser / IK 分词 / 专用检索引擎。</p>
 *
 * <p>示例：{@code "知源知识库"} → 知、知源、源、源知、知、知识、识、识库、库；
 * {@code "Recall@k 怎么算"} → recall、k、怎、怎么、么、么算、算。</p>
 */
public final class CjkTokenizer {

    private CjkTokenizer() {
    }

    /**
     * 分词并保留重复（用于统计词频 tf）。
     *
     * @param text 原始文本，可为 null
     * @return 词项列表；null/空文本返回空列表
     */
    public static List<String> tokenize(String text) {
        List<String> tokens = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return tokens;
        }
        StringBuilder latin = new StringBuilder();
        List<Integer> cjk = new ArrayList<>();
        for (int index = 0; index < text.length(); ) {
            int codePoint = text.codePointAt(index);
            index += Character.charCount(codePoint);
            if (isCjk(codePoint)) {
                flushLatin(latin, tokens);
                cjk.add(codePoint);
            } else if (Character.isLetterOrDigit(codePoint)) {
                flushCjk(cjk, tokens);
                latin.appendCodePoint(Character.toLowerCase(codePoint));
            } else {
                flushLatin(latin, tokens);
                flushCjk(cjk, tokens);
            }
        }
        flushLatin(latin, tokens);
        flushCjk(cjk, tokens);
        return tokens;
    }

    /**
     * 分词并去重（用于查询侧：同一个词只算一次分）。
     *
     * @param text 原始文本
     * @return 去重后的词项列表
     */
    public static List<String> distinctTokens(String text) {
        return tokenize(text).stream().distinct().toList();
    }

    private static void flushLatin(StringBuilder latin, List<String> tokens) {
        if (!latin.isEmpty()) {
            tokens.add(latin.toString());
            latin.setLength(0);
        }
    }

    private static void flushCjk(List<Integer> cjk, List<String> tokens) {
        for (int index = 0; index < cjk.size(); index++) {
            tokens.add(new String(Character.toChars(cjk.get(index))));
            if (index + 1 < cjk.size()) {
                tokens.add(new String(Character.toChars(cjk.get(index)))
                        + new String(Character.toChars(cjk.get(index + 1))));
            }
        }
        cjk.clear();
    }

    private static boolean isCjk(int codePoint) {
        return (codePoint >= 0x4E00 && codePoint <= 0x9FFF)
                || (codePoint >= 0x3400 && codePoint <= 0x4DBF)
                || (codePoint >= 0xF900 && codePoint <= 0xFAFF)
                || (codePoint >= 0x20000 && codePoint <= 0x2FA1F);
    }
}
