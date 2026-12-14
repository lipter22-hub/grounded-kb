package com.zhiyuan.kb.agent;

import com.zhiyuan.kb.common.api.ApiResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Agent 问答接口：POST /api/agent/chat。
 *
 * <p>请求体为 {@link AgentRequest}（question 必填、topK 可选），返回 {@link AgentResponse}；
 * 参数校验/业务异常沿用全局异常处理器（空问题/超长问题 → 400，响应体为 ApiResponse 错误结构）。</p>
 */
@RestController
@RequestMapping("/api/agent")
@ConditionalOnProperty(prefix = "app.agent", name = "enabled", havingValue = "true", matchIfMissing = true)
public class AgentController {

    private final AgentService agentService;

    public AgentController(AgentService agentService) {
        this.agentService = agentService;
    }

    /**
     * Agent 问答。
     *
     * @param request 请求体（可为 null，交给服务层统一报「问题不能为空」）
     * @return 统一响应结构包装的 Agent 结果
     */
    @PostMapping("/chat")
    public ApiResponse<AgentResponse> chat(@RequestBody(required = false) AgentRequest request) {
        AgentRequest actual = request == null ? new AgentRequest(null, null) : request;
        return ApiResponse.success(agentService.run(actual.question(), actual.topK()));
    }
}
