package com.zhiyuan.kb.retrieval.bm25;

import com.zhiyuan.kb.retrieval.tokenizer.CjkTokenizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 内存版 BM25 索引（演示规模：几十~几千个切块，查询时构建）。
 *
 * <p>公式：{@code score(D) = Σ idf(t) * tf(t,D) * (k1 + 1) / (tf(t,D) + k1 * (1 - b + b * |D| / avgdl))}，
 * 其中 {@code idf(t) = ln(1 + (N - df(t) + 0.5) / (df(t) + 0.5))}，k1=1.2、b=0.75。</p>
 */
public final class Bm25Index {

    public static final double K1 = 1.2;
    public static final double B = 0.75;

    private final List<Doc> docs;
    private final List<Map<String, Integer>> termFrequencies = new ArrayList<>();
    private final Map<String, Integer> documentFrequencies = new HashMap<>();
    private final double averageLength;

    /**
     * 构建索引（一次查询一次构建，切块规模大时应改为常驻索引或检索服务）。
     *
     * @param docs 切块列表
     */
    public Bm25Index(List<Doc> docs) {
        this.docs = List.copyOf(docs);
        int totalLength = 0;
        for (Doc doc : this.docs) {
            List<String> tokens = CjkTokenizer.tokenize(doc.content());
            totalLength += tokens.size();
            Map<String, Integer> tf = new HashMap<>();
            for (String token : tokens) {
                tf.merge(token, 1, Integer::sum);
            }
            termFrequencies.add(tf);
            for (String token : tf.keySet()) {
                documentFrequencies.merge(token, 1, Integer::sum);
            }
        }
        this.averageLength = this.docs.isEmpty()
                ? 1.0
                : Math.max(1.0, (double) totalLength / this.docs.size());
    }

    /**
     * 检索最相关的切块。
     *
     * @param query 查询文本
     * @param limit 最多返回条数
     * @return 按 BM25 分数降序的命中；分数为 0 的不返回
     */
    public List<Hit> search(String query, int limit) {
        List<String> queryTokens = CjkTokenizer.distinctTokens(query);
        if (queryTokens.isEmpty() || docs.isEmpty() || limit <= 0) {
            return List.of();
        }
        List<Hit> hits = new ArrayList<>();
        for (int index = 0; index < docs.size(); index++) {
            Map<String, Integer> tf = termFrequencies.get(index);
            int documentLength = 0;
            for (int frequency : tf.values()) {
                documentLength += frequency;
            }
            double score = 0.0;
            for (String token : queryTokens) {
                Integer frequency = tf.get(token);
                if (frequency == null) {
                    continue;
                }
                int documentFrequency = documentFrequencies.getOrDefault(token, 0);
                double idf = Math.log(1.0 + (docs.size() - documentFrequency + 0.5) / (documentFrequency + 0.5));
                double denominator = frequency + K1 * (1 - B + B * documentLength / averageLength);
                score += idf * frequency * (K1 + 1) / denominator;
            }
            if (score > 0) {
                hits.add(new Hit(docs.get(index).chunkId(), score));
            }
        }
        hits.sort(Comparator.comparingDouble(Hit::score).reversed().thenComparingLong(Hit::chunkId));
        return hits.size() > limit ? List.copyOf(hits.subList(0, limit)) : List.copyOf(hits);
    }

    /** 参与索引的切块。 */
    public record Doc(long chunkId, String content) {
    }

    /** 一条命中：切块 ID + BM25 分数。 */
    public record Hit(long chunkId, double score) {
    }
}
