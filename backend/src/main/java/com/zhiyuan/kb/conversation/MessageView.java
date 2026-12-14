package com.zhiyuan.kb.conversation;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.zhiyuan.kb.chat.ChatCitation;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 会话消息视图（GET /api/conversations/{id} 的 messages 数组项）。
 *
 * <p>字段与前端 ChatView 读取的 history 结构对齐：{@code role/content/citations/createdAt}，
 * assistant 消息额外还原 {@code refused/cached/rewrittenQuery}（user 消息为 null，JSON 中省略）。</p>
 *
 * @param role           角色：user / assistant
 * @param content        消息文本
 * @param citations      引用列表（user 消息为空数组）
 * @param createdAt      创建时间（timestamptz，ISO-8601 序列化，前端 new Date 可直接解析）
 * @param refused        是否拒答（仅 assistant 消息有值）
 * @param cached         是否命中缓存（仅 assistant 消息有值）
 * @param rewrittenQuery 改写后的问题（仅 assistant 消息且发生过改写时有值）
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record MessageView(String role,
                          String content,
                          List<ChatCitation> citations,
                          OffsetDateTime createdAt,
                          Boolean refused,
                          Boolean cached,
                          String rewrittenQuery) {

    public MessageView {
        citations = citations == null ? List.of() : List.copyOf(citations);
    }
}
