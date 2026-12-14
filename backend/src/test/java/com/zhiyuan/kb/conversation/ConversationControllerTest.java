package com.zhiyuan.kb.conversation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.chat.ChatCitation;
import com.zhiyuan.kb.common.exception.BusinessException;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * ConversationController 接口契约测试：GET /api/conversations/{id} 的 200/404/400 与字段还原。
 * 会话关闭时 Controller 不装配的 404 行为见 {@link ConversationControllerDisabledTest}。
 */
@WebMvcTest(controllers = ConversationController.class,
        excludeFilters = @ComponentScan.Filter(
                type = FilterType.ASSIGNABLE_TYPE,
                classes = com.zhiyuan.kb.common.ratelimit.RateLimitFilter.class))
class ConversationControllerTest {

    private static final OffsetDateTime T0 = OffsetDateTime.parse("2026-12-14T12:00:00+08:00");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private ConversationService conversationService;

    @Test
    void detail_returnsConversationWithMessagesAndRestoredMetadata() throws Exception {
        ChatCitation citation = new ChatCitation(1, 101L, 11L, "评测体系.md", 0, "指标", "Recall@5 是 0.9");
        ConversationDetail detail = new ConversationDetail(7L, "历史摘要", List.of(
                new MessageView("user", "什么是 RRF？", List.of(), T0, null, null, null),
                new MessageView("assistant", "RRF 是倒数排名融合 [1]", List.of(citation), T0.plusSeconds(1),
                        false, true, "RRF 是什么"),
                new MessageView("assistant", "旧回答 [1]", List.of(citation), T0.plusSeconds(3),
                        null, null, null)));
        when(conversationService.getDetail(7L)).thenReturn(detail);

        MvcResult result = mockMvc.perform(get("/api/conversations/7"))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsByteArray());
        assertThat(body.path("code").asInt()).isEqualTo(200);
        JsonNode data = body.path("data");
        assertThat(data.path("conversationId").asLong()).isEqualTo(7L);
        assertThat(data.path("summary").asText()).isEqualTo("历史摘要");
        JsonNode messages = data.path("messages");
        assertThat(messages.isArray()).isTrue();
        assertThat(messages).hasSize(3);

        JsonNode user = messages.get(0);
        assertThat(user.path("role").asText()).isEqualTo("user");
        assertThat(user.path("content").asText()).isEqualTo("什么是 RRF？");
        assertThat(user.path("citations").isArray()).isTrue();
        assertThat(user.path("citations")).isEmpty();
        assertThat(user.path("createdAt").asText()).startsWith("2026-12-14T12:00:00");
        // @JsonInclude(NON_NULL)：user 消息不输出 refused/cached/rewrittenQuery
        assertThat(user.has("refused")).isFalse();
        assertThat(user.has("cached")).isFalse();
        assertThat(user.has("rewrittenQuery")).isFalse();

        JsonNode assistant = messages.get(1);
        assertThat(assistant.path("role").asText()).isEqualTo("assistant");
        assertThat(assistant.path("content").asText()).isEqualTo("RRF 是倒数排名融合 [1]");
        assertThat(assistant.path("citations")).hasSize(1);
        JsonNode citationNode = assistant.path("citations").get(0);
        assertThat(citationNode.path("index").asInt()).isEqualTo(1);
        assertThat(citationNode.path("chunkId").asLong()).isEqualTo(101L);
        assertThat(citationNode.path("documentId").asLong()).isEqualTo(11L);
        assertThat(citationNode.path("documentName").asText()).isEqualTo("评测体系.md");
        assertThat(citationNode.path("chunkIndex").asInt()).isEqualTo(0);
        assertThat(citationNode.path("heading").asText()).isEqualTo("指标");
        assertThat(citationNode.path("content").asText()).isEqualTo("Recall@5 是 0.9");
        assertThat(assistant.path("refused").asBoolean()).isFalse();
        assertThat(assistant.path("cached").asBoolean()).isTrue();
        assertThat(assistant.path("rewrittenQuery").asText()).isEqualTo("RRF 是什么");
        assertThat(assistant.path("createdAt").asText()).startsWith("2026-12-14T12:00:01");

        // 旧格式消息（无元数据）：citations 正常还原，refused/cached/rewrittenQuery 省略
        JsonNode legacy = messages.get(2);
        assertThat(legacy.path("citations")).hasSize(1);
        assertThat(legacy.has("refused")).isFalse();
        assertThat(legacy.has("cached")).isFalse();
        assertThat(legacy.has("rewrittenQuery")).isFalse();
    }

    @Test
    void detail_conversationNotFound_returns404() throws Exception {
        when(conversationService.getDetail(999L))
                .thenThrow(new BusinessException(HttpStatus.NOT_FOUND, "会话不存在"));

        MvcResult result = mockMvc.perform(get("/api/conversations/999"))
                .andExpect(status().isNotFound())
                .andReturn();

        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsByteArray());
        assertThat(body.path("code").asInt()).isEqualTo(404);
        assertThat(body.path("message").asText()).isEqualTo("会话不存在");
    }

    @Test
    void detail_nonNumericId_returns400WithoutCallingService() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/conversations/abc"))
                .andExpect(status().isBadRequest())
                .andReturn();

        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsByteArray());
        assertThat(body.path("code").asInt()).isEqualTo(400);
        assertThat(body.path("message").asText()).contains("参数格式错误");
        verifyNoInteractions(conversationService);
    }
}
