package com.zhiyuan.kb.conversation;

import java.time.OffsetDateTime;

/**
 * conversation 表的一行（会话元数据 + 摘要状态）。
 *
 * @param id              会话 id（BIGSERIAL）
 * @param summary         历史摘要文本（未摘要时为 null）
 * @param summarizedUntil 已被摘要覆盖的最后一条消息 id（初始 0，即还没有任何消息被摘要）
 * @param createdAt       创建时间
 * @param updatedAt       最近更新时间
 */
public record ConversationRow(long id,
                              String summary,
                              long summarizedUntil,
                              OffsetDateTime createdAt,
                              OffsetDateTime updatedAt) {
}
