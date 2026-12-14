package com.zhiyuan.kb.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.chat.ChatCitation;
import com.zhiyuan.kb.common.exception.BusinessException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * AgentController 接口契约测试：POST /api/agent/chat 的成功响应、参数错误 400 与请求体异常。
 * app.agent.enabled=false 时的 404 行为见 {@link AgentControllerDisabledTest}。
 */
@WebMvcTest(controllers = AgentController.class,
        excludeFilters = @ComponentScan.Filter(
                type = FilterType.ASSIGNABLE_TYPE,
                classes = com.zhiyuan.kb.common.ratelimit.RateLimitFilter.class))
class AgentControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private AgentService agentService;

    @Test
    void chat_returnsAnswerWithCitationsStepsAndLatency() throws Exception {
        ChatCitation citation = new ChatCitation(1, 101L, 11L, "评测体系.md", 0, "指标", "Recall@5 是 0.9");
        List<AgentStep> steps = List.of(
                new AgentStep(1, "knowledge_search", "{\"query\":\"Recall@5\"}",
                        "{\"query\":\"Recall@5\",\"total\":1}"),
                new AgentStep(2, "calculator", "{\"expression\":\"0.9*100\"}", "90"));
        when(agentService.run("Recall@5 怎么算？", 3))
                .thenReturn(new AgentResponse("Recall@5 是 0.9 [1]，乘以 100 是 90。", false,
                        List.of(citation), steps, 120L));

        MvcResult result = mockMvc.perform(post("/api/agent/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"Recall@5 怎么算？\",\"topK\":3}"
                                .getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsByteArray());
        assertThat(body.path("code").asInt()).isEqualTo(200);
        JsonNode data = body.path("data");
        assertThat(data.path("answer").asText()).isEqualTo("Recall@5 是 0.9 [1]，乘以 100 是 90。");
        assertThat(data.path("refused").asBoolean()).isFalse();
        assertThat(data.path("latencyMs").asLong()).isEqualTo(120L);
        assertThat(data.path("citations")).hasSize(1);
        JsonNode citationNode = data.path("citations").get(0);
        assertThat(citationNode.path("index").asInt()).isEqualTo(1);
        assertThat(citationNode.path("chunkId").asLong()).isEqualTo(101L);
        assertThat(citationNode.path("documentName").asText()).isEqualTo("评测体系.md");
        assertThat(data.path("steps")).hasSize(2);
        JsonNode step1 = data.path("steps").get(0);
        assertThat(step1.path("step").asInt()).isEqualTo(1);
        assertThat(step1.path("tool").asText()).isEqualTo("knowledge_search");
        assertThat(step1.path("input").asText()).isEqualTo("{\"query\":\"Recall@5\"}");
        assertThat(step1.path("output").asText()).isEqualTo("{\"query\":\"Recall@5\",\"total\":1}");
        JsonNode step2 = data.path("steps").get(1);
        assertThat(step2.path("step").asInt()).isEqualTo(2);
        assertThat(step2.path("tool").asText()).isEqualTo("calculator");
        assertThat(step2.path("output").asText()).isEqualTo("90");
    }

    @Test
    void chat_withoutTopK_passesNullTopKAndReturnsRefusal() throws Exception {
        when(agentService.run("今天天气怎么样？", null))
                .thenReturn(new AgentResponse("知识库中未找到相关内容。", true, List.of(), List.of(), 8L));

        MvcResult result = mockMvc.perform(post("/api/agent/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"今天天气怎么样？\"}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsByteArray()).path("data");
        assertThat(data.path("refused").asBoolean()).isTrue();
        assertThat(data.path("answer").asText()).isEqualTo("知识库中未找到相关内容。");
        assertThat(data.path("citations").isArray()).isTrue();
        assertThat(data.path("citations")).isEmpty();
        assertThat(data.path("steps").isArray()).isTrue();
        assertThat(data.path("steps")).isEmpty();
        assertThat(data.path("latencyMs").asLong()).isEqualTo(8L);
    }

    @Test
    void chat_blankQuestion_returns400WithUnifiedError() throws Exception {
        when(agentService.run("", null))
                .thenThrow(new BusinessException(HttpStatus.BAD_REQUEST, "问题不能为空"));

        MvcResult result = mockMvc.perform(post("/api/agent/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"\"}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isBadRequest())
                .andReturn();

        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsByteArray());
        assertThat(body.path("code").asInt()).isEqualTo(400);
        assertThat(body.path("message").asText()).isEqualTo("问题不能为空");
    }

    @Test
    void chat_malformedJson_returns400() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/agent/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{not-json".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isBadRequest())
                .andReturn();

        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsByteArray());
        assertThat(body.path("code").asInt()).isEqualTo(400);
    }
}
