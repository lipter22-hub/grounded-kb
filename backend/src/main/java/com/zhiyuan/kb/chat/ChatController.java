package com.zhiyuan.kb.chat;

import com.zhiyuan.kb.common.api.ApiResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 问答接口：同步 JSON 与 SSE 流式两种形式。
 */
@RestController
@RequestMapping("/api/chat")
@ConditionalOnProperty(prefix = "app.chat", name = "enabled", havingValue = "true", matchIfMissing = true)
public class ChatController {

    private final ChatService chatService;

    public ChatController(ChatService chatService) {
        this.chatService = chatService;
    }

    /**
     * 同步问答（Day6 评测脚本也用它，便于一次拿到完整答案）。
     *
     * @param request 问答请求
     * @return 统一响应
     */
    @PostMapping
    public ApiResponse<ChatResponse> ask(@RequestBody(required = false) ChatRequest request) {
        ChatRequest actual = request == null ? new ChatRequest(null, null) : request;
        return ApiResponse.success(chatService.ask(actual.question(), actual.topK()));
    }

    /**
     * 流式问答：返回 text/event-stream，事件协议见 {@link ChatService#stream(String, Integer)}。
     *
     * @param request 问答请求
     * @return SSE 连接
     */
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestBody(required = false) ChatRequest request) {
        ChatRequest actual = request == null ? new ChatRequest(null, null) : request;
        return chatService.stream(actual.question(), actual.topK());
    }
}
