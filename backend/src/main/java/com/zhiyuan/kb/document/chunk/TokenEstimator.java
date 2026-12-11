package com.zhiyuan.kb.document.chunk;

import org.springframework.stereotype.Component;

/**
 * 粗略 token 估算器。
 *
 * <p>真正的 tokenizer 依赖具体模型（不同模型分词规则不同），这里只做"够用"的估算：</p>
 * <ul>
 *   <li>一个中文字符 ≈ 1 token；</li>
 *   <li>连续的一个英文单词/数字串 ≈ 1 token；</li>
 *   <li>标点、空格不计。</li>
 * </ul>
 *
 * <p>它只用于展示/统计和后续控制上下文长度，不追求精确。</p>
 *
 * @author zhiyuan
 */
@Component
public class TokenEstimator {

    /**
     * 估算一段文字的 token 数。
     *
     * @param text 文本，可为 null
     * @return 估算值，空文本返回 0
     */
    public int estimate(String text) {
        if (text == null || text.isBlank()) {
            return 0;
        }
        int tokens = 0;
        boolean inWord = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (isCjk(c)) {
                // 中文（及日文假名等）一个字 ≈ 一个 token
                tokens++;
                inWord = false;
            } else if (Character.isLetterOrDigit(c)) {
                // 字母/数字：连续一段算一个 token（例如 "hello"、"2026"）
                if (!inWord) {
                    tokens++;
                    inWord = true;
                }
            } else {
                // 空格、标点、换行：结束当前单词，本身不计
                inWord = false;
            }
        }
        return tokens;
    }

    /** 是否 CJK 表意文字（中日韩统一表意文字 + 扩展 A + 兼容区）。 */
    private static boolean isCjk(char c) {
        return (c >= '\u4E00' && c <= '\u9FFF')
                || (c >= '\u3400' && c <= '\u4DBF')
                || (c >= '\uF900' && c <= '\uFAFF');
    }
}
