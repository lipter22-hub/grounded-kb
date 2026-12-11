package com.zhiyuan.kb.embedding;

/**
 * 向量与 pgvector 文本字面量互转工具。
 */
public final class VectorFormatter {

    private VectorFormatter() {
    }

    /**
     * 把 float 向量格式化成 pgvector 可解析的字面量，如 {@code [0.1,0.2]}。
     *
     * <p>配合 SQL 中的 {@code CAST(? AS vector)} 使用。</p>
     */
    public static String toPgVectorLiteral(float[] vector) {
        if (vector == null) {
            throw new IllegalArgumentException("vector 不能为 null");
        }
        StringBuilder builder = new StringBuilder(vector.length * 10).append('[');
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                builder.append(',');
            }
            builder.append(vector[i]);
        }
        return builder.append(']').toString();
    }
}
