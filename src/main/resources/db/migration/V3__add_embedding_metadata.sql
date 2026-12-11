-- Day 3：向量化相关
-- 1) 记录文档完成向量化的时间（对应 EMBEDDED 状态）
ALTER TABLE document ADD COLUMN IF NOT EXISTS embedded_at TIMESTAMPTZ;

-- 2) chunk 向量的近邻索引（pgvector HNSW，余弦距离）
CREATE INDEX IF NOT EXISTS idx_document_chunk_embedding
    ON document_chunk USING hnsw (embedding vector_cosine_ops);
