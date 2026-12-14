package com.zhiyuan.kb.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.common.exception.BusinessException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * ChatController 接口契约测试：成功响应、参数错误 400 与 SSE 返回。
 */
@WebMvcTest(controllers = ChatController.class,
        excludeFilters = @org.springframework.context.annotation.ComponentScan.Filter(
                type = org.springframework.context.annotation.FilterType.ASSIGNABLE_TYPE,
                classes = com.zhiyuan.kb.common.ratelimit.RateLimitFilter.class))
class ChatControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private ChatService chatService;

    @Test
    void ask_returnsUnifiedResponse() throws Exception {
        ChatCitation citation = new ChatCitation(1, 10L, 20L, "文档.md", 3, "标题", "原文");
        when(chatService.ask("问题", null, null))
                .thenReturn(new ChatResponse("问题", false, "回答[1]", List.of(citation), 15L,
                        "42", "改写后的问题", false));

        MvcResult result = mockMvc.perform(post("/api/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"问题\"}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsByteArray());
        assertThat(body.path("code").asInt()).isEqualTo(200);
        assertThat(body.path("data").path("refused").asBoolean()).isFalse();
        assertThat(body.path("data").path("answer").asText()).isEqualTo("回答[1]");
        assertThat(body.path("data").path("citations").get(0).path("documentName").asText())
                .isEqualTo("文档.md");
        // 新增字段：conversationId / rewrittenQuery / cached（与前端 api.js 对齐）
        assertThat(body.path("data").path("conversationId").asText()).isEqualTo("42");
        assertThat(body.path("data").path("rewrittenQuery").asText()).isEqualTo("改写后的问题");
        assertThat(body.path("data").path("cached").asBoolean()).isFalse();
    }

    @Test
    void ask_withConversationId_passesConversationIdToService() throws Exception {
        when(chatService.ask("追问", 3, "42"))
                .thenReturn(new ChatResponse("追问", false, "回答[1]", List.of(), 8L,
                        "42", null, true));

        MvcResult result = mockMvc.perform(post("/api/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"追问\",\"topK\":3,\"conversationId\":\"42\"}"
                                .getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsByteArray()).path("data");
        assertThat(data.path("conversationId").asText()).isEqualTo("42");
        assertThat(data.path("cached").asBoolean()).isTrue();
        assertThat(data.path("rewrittenQuery").isNull()).isTrue();
    }

    @Test
    void ask_blankQuestion_returns400() throws Exception {
        when(chatService.ask("", null, null))
                .thenThrow(new BusinessException(HttpStatus.BAD_REQUEST, "问题不能为空"));

        mockMvc.perform(post("/api/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"\"}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void stream_returnsSseEvents() throws Exception {
        SseEmitter emitter = new SseEmitter();
        emitter.send(SseEmitter.event().name("done")
                .data("{\"answer\":\"好\"}", MediaType.APPLICATION_JSON));
        emitter.complete();
        when(chatService.stream("问题", null, null)).thenReturn(emitter);

        MvcResult result = mockMvc.perform(post("/api/chat/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"问题\"}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(request().asyncStarted())
                .andReturn();

        mockMvc.perform(asyncDispatch(result)).andExpect(status().isOk());
        String content = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(content).contains("event:done", "\"answer\":\"好\"");
    }
}
