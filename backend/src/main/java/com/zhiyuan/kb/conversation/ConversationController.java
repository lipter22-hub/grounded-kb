package com.zhiyuan.kb.conversation;

import com.zhiyuan.kb.common.api.ApiResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 会话历史接口：前端刷新页面/换设备后按 conversationId 恢复聊天记录。
 *
 * <p>会话不存在返回 404（{@code BusinessException} → 统一错误响应）；app.conversation.enabled=false
 * 时整个 Controller 不装配，访问路径得到统一的 404「接口不存在」。</p>
 */
@RestController
@RequestMapping("/api/conversations")
@ConditionalOnProperty(prefix = "app.conversation", name = "enabled", havingValue = "true", matchIfMissing = true)
public class ConversationController {

    private final ConversationService conversationService;

    public ConversationController(ConversationService conversationService) {
        this.conversationService = conversationService;
    }

    /**
     * 查询会话详情（消息列表 + 摘要 + 每条 assistant 消息的 refused/cached/rewrittenQuery）。
     *
     * @param id 会话 id（路径参数；非数字由全局异常处理器转成 400）
     * @return 统一响应
     */
    @GetMapping("/{id}")
    public ApiResponse<ConversationDetail> detail(@PathVariable("id") Long id) {
        return ApiResponse.success(conversationService.getDetail(id));
    }
}
