package com.zhiyuan.kb.conversation;

import java.time.OffsetDateTime;

/**
 * chat_message 表的一行（一条会话消息）。
 *
 * @param id             消息 id（BIGSERIAL，同一会话内按 id 升序即时间顺序）
 * @param conversationId 所属会话 id
 * @param role           角色：user / assistant
 * @param content        消息文本
 * @param citationsJson  引用 JSON 原文（user 消息为 null；assistant 消息为引用数组或带元数据的对象）
 * @param createdAt      创建时间
 */
public record MessageRow(long id,
                         long conversationId,
                         String role,
                         String content,
                         String citationsJson,
                         OffsetDateTime createdAt) {
}
