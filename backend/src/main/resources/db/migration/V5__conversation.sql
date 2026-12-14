-- 多轮会话：conversation 保存会话与滚动摘要，chat_message 保存每一轮问答。
-- 历史加载策略：id > summarized_until 的消息保留原文（最近对话）；更早的消息被压缩进 summary。
CREATE TABLE conversation (
    id BIGSERIAL PRIMARY KEY,
    summary TEXT,
    summarized_until BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE chat_message (
    id BIGSERIAL PRIMARY KEY,
    conversation_id BIGINT NOT NULL REFERENCES conversation (id) ON DELETE CASCADE,
    role VARCHAR(16) NOT NULL CHECK (role IN ('user', 'assistant')),
    content TEXT NOT NULL,
    citations JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_chat_message_conversation ON chat_message (conversation_id, id);
