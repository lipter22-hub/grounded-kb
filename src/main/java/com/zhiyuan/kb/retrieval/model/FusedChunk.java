package com.zhiyuan.kb.retrieval.model;

/**
 * RRF 融合后的切块，同时保留两路召回各自的名次和分数，便于前端展示「检索证据」与排查排序问题。
 */
public class FusedChunk {

    private final Long chunkId;
    private final Long documentId;
    private final String documentName;
    private final Integer chunkIndex;
    private final String heading;
    private final String content;
    private double fusedScore;
    private Integer vectorRank;
    private Double vectorScore;
    private Integer keywordRank;
    private Double keywordScore;

    public FusedChunk(RetrievedChunk chunk) {
        this.chunkId = chunk.getChunkId();
        this.documentId = chunk.getDocumentId();
        this.documentName = chunk.getDocumentName();
        this.chunkIndex = chunk.getChunkIndex();
        this.heading = chunk.getHeading();
        this.content = chunk.getContent();
    }

    /**
     * 记录来自向量召回的贡献。
     *
     * @param rank         向量召回名次（从 1 开始）
     * @param score        向量余弦相似度
     * @param contribution 该路对 RRF 总分的贡献
     */
    public void addVector(int rank, double score, double contribution) {
        this.vectorRank = rank;
        this.vectorScore = score;
        this.fusedScore += contribution;
    }

    /**
     * 记录来自关键词召回的贡献。
     *
     * @param rank         关键词召回名次（从 1 开始）
     * @param score        BM25 分数
     * @param contribution 该路对 RRF 总分的贡献
     */
    public void addKeyword(int rank, double score, double contribution) {
        this.keywordRank = rank;
        this.keywordScore = score;
        this.fusedScore += contribution;
    }

    public Long getChunkId() {
        return chunkId;
    }

    public Long getDocumentId() {
        return documentId;
    }

    public String getDocumentName() {
        return documentName;
    }

    public Integer getChunkIndex() {
        return chunkIndex;
    }

    public String getHeading() {
        return heading;
    }

    public String getContent() {
        return content;
    }

    public double getFusedScore() {
        return fusedScore;
    }

    public Integer getVectorRank() {
        return vectorRank;
    }

    public Double getVectorScore() {
        return vectorScore;
    }

    public Integer getKeywordRank() {
        return keywordRank;
    }

    public Double getKeywordScore() {
        return keywordScore;
    }
}
