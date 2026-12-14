package com.zhiyuan.kb.agent;

import com.zhiyuan.kb.chat.ChatCitation;
import java.util.List;

/**
 * Agent 问答响应。
 *
 * @param answer     最终回答（含 [n] 引用标记；拒答时为固定拒答文案）
 * @param refused    是否拒答：三档规则——有知识库引用时 false；无引用但 calculator/current_time 等非检索工具成功执行且模型给出有效文本时 false；其余（直接作答、knowledge_search 无引用、工具失败、仅有拒答/空文本）为 true
 * @param citations  引用列表，编号与回答中的 [n] 对应（按收集顺序 1..n 重新编号）
 * @param steps      工具调用记录（按执行顺序）
 * @param latencyMs  本次问答总耗时（毫秒）
 */
public record AgentResponse(String answer,
                            boolean refused,
                            List<ChatCitation> citations,
                            List<AgentStep> steps,
                            long latencyMs) {

    public AgentResponse {
        citations = citations == null ? List.of() : List.copyOf(citations);
        steps = steps == null ? List.of() : List.copyOf(steps);
    }
}
