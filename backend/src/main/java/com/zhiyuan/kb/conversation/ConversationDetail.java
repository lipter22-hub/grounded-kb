package com.zhiyuan.kb.conversation;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/**
 * 会话详情（GET /api/conversations/{id} 的 data）。
 *
 * @param conversationId 会话 id
 * @param summary        历史摘要（没生成过摘要时为 null，前端按空串处理）
 * @param messages       全部消息（按时间/id 升序）
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ConversationDetail(Long conversationId,
                                 String summary,
                                 List<MessageView> messages) {

    public ConversationDetail {
        messages = messages == null ? List.of() : List.copyOf(messages);
    }
}
