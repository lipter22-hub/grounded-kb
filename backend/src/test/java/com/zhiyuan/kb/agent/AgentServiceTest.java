package com.zhiyuan.kb.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.agent.tools.AgentTool;
import com.zhiyuan.kb.agent.tools.CalculatorTool;
import com.zhiyuan.kb.agent.tools.CurrentTimeTool;
import com.zhiyuan.kb.agent.tools.KnowledgeSearchTool;
import com.zhiyuan.kb.chat.ChatCitation;
import com.zhiyuan.kb.chat.LlmClient;
import com.zhiyuan.kb.chat.LlmToolCall;
import com.zhiyuan.kb.chat.LlmToolResponse;
import com.zhiyuan.kb.common.exception.BusinessException;
import com.zhiyuan.kb.config.ChatProperties;
import com.zhiyuan.kb.metrics.QaMetrics;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * AgentService 单元测试（mock LlmClient / QaMetrics，工具用可控 StubTool 或真实工具）：
 * 两阶段工具循环、OpenAI 消息格式、引用收集与全局重编号、拒答判定、maxSteps 兜底、
 * 工具错误/未知工具/非法参数、topK 默认值、输出截断与指标上报。
 */
@ExtendWith(MockitoExtension.class)
class AgentServiceTest {

    @Mock
    private LlmClient llmClient;

    @Mock
    private QaMetrics qaMetrics;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private ChatProperties chatProperties;

    private AgentProperties agentProperties;

    /** 记录每次 completeWithTools 调用时的入参快照（messages 是可变列表，必须在调用时刻拷贝）。 */
    private final List<LlmCall> recordedCalls = new ArrayList<>();

    /** 预置的模型返回队列（按调用顺序出队）。 */
    private final Deque<LlmToolResponse> queuedResponses = new ArrayDeque<>();

    @BeforeEach
    void setUp() {
        chatProperties = new ChatProperties();
        chatProperties.setTopK(5);
        chatProperties.setRetrievalCandidates(10);
        agentProperties = new AgentProperties();
        agentProperties.setMaxSteps(4);
        agentProperties.setToolOutputMaxChars(300);
        recordedCalls.clear();
        queuedResponses.clear();
    }

    // ---------------------------------------------------------------- 两阶段循环 / 引用收集

    @Test
    void run_twoPhaseToolLoop_collectsCitationsStepsAndOpenAiMessages() throws Exception {
        // 调大截断上限，便于在测试里直接解析 AgentStep.output() 的完整 JSON；截断行为另有专门用例
        agentProperties.setToolOutputMaxChars(2000);
        StubTool search = new StubTool(KnowledgeSearchTool.NAME, searchJson(
                cite(101L, "评测体系.md", "指标", "Recall@5 是 0.9，MRR 是 0.8"),
                cite(102L, "部署手册.md", "", "环境变量 DASHSCOPE_API_KEY 必填")));
        StubTool calculator = new StubTool("calculator", "42");
        stubLlm(
                new LlmToolResponse("", List.of(
                        new LlmToolCall("call_1", "knowledge_search", "{\"query\":\"Recall@5\"}"),
                        new LlmToolCall("call_2", "calculator", "{\"expression\":\"6*7\"}"))),
                new LlmToolResponse("Recall@5 是 0.9 [1]，部署需要环境变量 [2]。", List.of()));
        AgentService service = service(search, calculator);

        AgentResponse response = service.run("Recall@5 是多少", null);

        assertThat(response.refused()).isFalse();
        assertThat(response.answer()).isEqualTo("Recall@5 是 0.9 [1]，部署需要环境变量 [2]。");
        assertThat(response.latencyMs()).isGreaterThanOrEqualTo(0L);

        // 引用：按 knowledge_search 返回顺序编号 1..n
        assertThat(response.citations()).hasSize(2);
        ChatCitation first = response.citations().get(0);
        assertThat(first.index()).isEqualTo(1);
        assertThat(first.chunkId()).isEqualTo(101L);
        assertThat(first.documentId()).isEqualTo(1101L);
        assertThat(first.documentName()).isEqualTo("评测体系.md");
        assertThat(first.chunkIndex()).isEqualTo(0);
        assertThat(first.heading()).isEqualTo("指标");
        assertThat(first.content()).isEqualTo("Recall@5 是 0.9，MRR 是 0.8");
        ChatCitation second = response.citations().get(1);
        assertThat(second.index()).isEqualTo(2);
        assertThat(second.chunkId()).isEqualTo(102L);
        assertThat(second.documentName()).isEqualTo("部署手册.md");
        assertThat(second.heading()).isEmpty();

        // 步骤：记录工具名/入参/输出；knowledge_search 输出是全局重编号后的 JSON
        assertThat(response.steps()).hasSize(2);
        AgentStep step1 = response.steps().get(0);
        assertThat(step1.step()).isEqualTo(1);
        assertThat(step1.tool()).isEqualTo("knowledge_search");
        assertThat(step1.input()).isEqualTo("{\"query\":\"Recall@5\"}");
        JsonNode step1Output = objectMapper.readTree(step1.output());
        assertThat(step1Output.path("citations")).hasSize(2);
        assertThat(step1Output.path("citations").get(0).path("index").asInt()).isEqualTo(1);
        assertThat(step1Output.path("citations").get(1).path("index").asInt()).isEqualTo(2);
        assertThat(step1Output.path("total").asInt()).isEqualTo(2);
        AgentStep step2 = response.steps().get(1);
        assertThat(step2.step()).isEqualTo(2);
        assertThat(step2.tool()).isEqualTo("calculator");
        assertThat(step2.input()).isEqualTo("{\"expression\":\"6*7\"}");
        assertThat(step2.output()).isEqualTo("42");

        // 工具实际收到的参数：knowledge_search 未指定 topK → 用 app.chat.top-k=5 兜底
        assertThat(search.args()).hasSize(1);
        assertThat(search.args().get(0)).containsEntry("query", "Recall@5");
        assertThat(((Number) search.args().get(0).get("topK")).intValue()).isEqualTo(5);
        assertThat(calculator.args()).hasSize(1);
        assertThat(calculator.args().get(0)).containsEntry("expression", "6*7");

        // 模型两轮调用：第一轮只有 user 消息；第二轮为 OpenAI 兼容的 user → assistant(tool_calls) → tool → tool
        assertThat(recordedCalls).hasSize(2);
        LlmCall firstCall = recordedCalls.get(0);
        assertThat(firstCall.systemPrompt())
                .contains("knowledge_search", "calculator", "current_time");
        assertThat(firstCall.messages()).hasSize(1);
        assertThat(firstCall.messages().get(0)).containsEntry("role", "user");
        assertThat((String) firstCall.messages().get(0).get("content"))
                .contains("用户问题：Recall@5 是多少", "默认返回 5 条");
        assertThat(firstCall.tools()).hasSize(2);
        @SuppressWarnings("unchecked")
        Map<String, Object> searchSchema = (Map<String, Object>) firstCall.tools().get(0);
        assertThat(searchSchema).containsEntry("type", "function");
        @SuppressWarnings("unchecked")
        Map<String, Object> searchFunction = (Map<String, Object>) searchSchema.get("function");
        assertThat(searchFunction).containsEntry("name", "knowledge_search");
        assertThat((String) searchFunction.get("description")).isNotBlank();
        assertThat(searchFunction.get("parameters")).isInstanceOf(Map.class);

        LlmCall secondCall = recordedCalls.get(1);
        assertThat(secondCall.messages()).hasSize(4);
        Map<String, Object> userMessage = secondCall.messages().get(0);
        assertThat(userMessage).containsEntry("role", "user");
        Map<String, Object> assistantMessage = secondCall.messages().get(1);
        assertThat(assistantMessage).containsEntry("role", "assistant");
        assertThat(assistantMessage).containsEntry("content", "");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> toolCalls = (List<Map<String, Object>>) assistantMessage.get("tool_calls");
        assertThat(toolCalls).hasSize(2);
        assertThat(toolCalls.get(0)).containsEntry("id", "call_1").containsEntry("type", "function");
        @SuppressWarnings("unchecked")
        Map<String, Object> fn0 = (Map<String, Object>) toolCalls.get(0).get("function");
        assertThat(fn0).containsEntry("name", "knowledge_search").containsEntry("arguments", "{\"query\":\"Recall@5\"}");
        assertThat(toolCalls.get(1)).containsEntry("id", "call_2");
        @SuppressWarnings("unchecked")
        Map<String, Object> fn1 = (Map<String, Object>) toolCalls.get(1).get("function");
        assertThat(fn1).containsEntry("name", "calculator");

        Map<String, Object> toolMessage1 = secondCall.messages().get(2);
        assertThat(toolMessage1).containsEntry("role", "tool").containsEntry("tool_call_id", "call_1");
        JsonNode toolPayload1 = objectMapper.readTree((String) toolMessage1.get("content"));
        assertThat(toolPayload1.path("citations").get(0).path("index").asInt()).isEqualTo(1);
        assertThat(toolPayload1.path("citations").get(1).path("index").asInt()).isEqualTo(2);
        assertThat(toolPayload1.path("summary").asText())
                .contains("[1] 评测体系.md · 指标：", "[2] 部署手册.md：");
        Map<String, Object> toolMessage2 = secondCall.messages().get(3);
        assertThat(toolMessage2).containsEntry("role", "tool").containsEntry("tool_call_id", "call_2")
                .containsEntry("content", "42");

        // 指标：agent 模式、未拒答、未命中缓存、步数=工具调用数
        verify(qaMetrics).recordChat("agent", false, false, response.latencyMs());
        verify(qaMetrics).recordAgentSteps(2);
    }

    @Test
    void run_multipleSearches_reindexesCitationsGloballyAndDeduplicates() throws Exception {
        agentProperties.setToolOutputMaxChars(2000);
        StubTool search = new StubTool(KnowledgeSearchTool.NAME,
                searchJson(cite(101L, "A.md", "标题A", "内容A"), cite(102L, "B.md", "标题B", "内容B")),
                searchJson(cite(102L, "B.md", "标题B", "内容B"), cite(103L, "C.md", "标题C", "内容C")));
        stubLlm(
                new LlmToolResponse("", List.of(
                        new LlmToolCall("call_1", "knowledge_search", "{\"query\":\"one\"}"),
                        new LlmToolCall("call_2", "knowledge_search", "{\"query\":\"two\"}"))),
                new LlmToolResponse("结论 [1][2][3]", List.of()));
        AgentService service = service(search);

        AgentResponse response = service.run("对比一下", null);

        assertThat(response.refused()).isFalse();
        assertThat(response.answer()).isEqualTo("结论 [1][2][3]");
        assertThat(response.citations()).extracting(ChatCitation::index).containsExactly(1, 2, 3);
        assertThat(response.citations()).extracting(ChatCitation::chunkId).containsExactly(101L, 102L, 103L);
        assertThat(response.citations()).extracting(ChatCitation::documentName)
                .containsExactly("A.md", "B.md", "C.md");
        assertThat(response.steps()).hasSize(2);

        // 第二轮的两次检索：chunk 102 复用编号 2，chunk 103 新编号 3
        JsonNode secondToolOutput = objectMapper.readTree(response.steps().get(1).output());
        assertThat(secondToolOutput.path("citations").get(0).path("chunkId").asLong()).isEqualTo(102L);
        assertThat(secondToolOutput.path("citations").get(0).path("index").asInt()).isEqualTo(2);
        assertThat(secondToolOutput.path("citations").get(1).path("chunkId").asLong()).isEqualTo(103L);
        assertThat(secondToolOutput.path("citations").get(1).path("index").asInt()).isEqualTo(3);
        assertThat(secondToolOutput.path("summary").asText())
                .contains("[2] B.md · 标题B：内容B", "[3] C.md · 标题C：内容C")
                .doesNotContain("[1]");
        assertThat(secondToolOutput.path("total").asInt()).isEqualTo(2);

        // 回传给模型的 tool 消息同样使用重编号后的 JSON
        Map<String, Object> secondToolMessage = recordedCalls.get(1).messages().get(3);
        assertThat(secondToolMessage).containsEntry("tool_call_id", "call_2");
        JsonNode payload = objectMapper.readTree((String) secondToolMessage.get("content"));
        assertThat(payload.path("citations").get(0).path("index").asInt()).isEqualTo(2);
        assertThat(payload.path("citations").get(1).path("index").asInt()).isEqualTo(3);

        verify(qaMetrics).recordChat("agent", false, false, response.latencyMs());
        verify(qaMetrics).recordAgentSteps(2);
    }

    // ---------------------------------------------------------------- 拒答判定

    @Test
    void run_nonKnowledgeToolAnswerWithoutCitations_returnsToolBasedAnswer() {
        StubTool calculator = new StubTool("calculator", "2");
        stubLlm(
                new LlmToolResponse("", List.of(new LlmToolCall("call_1", "calculator", "{\"expression\":\"1+1\"}"))),
                new LlmToolResponse("计算结果是 2。", List.of()));
        AgentService service = service(calculator);

        AgentResponse response = service.run("1+1 等于几", null);

        // 计算类问题由 calculator 工具给出结果，不依赖知识库引用 → 不算拒答，回答为模型最终文本
        assertThat(response.refused()).isFalse();
        assertThat(response.answer()).isEqualTo("计算结果是 2。");
        assertThat(response.citations()).isEmpty();
        assertThat(response.steps()).hasSize(1);
        assertThat(response.steps().get(0).tool()).isEqualTo("calculator");
        assertThat(response.steps().get(0).output()).isEqualTo("2");

        verify(qaMetrics).recordChat("agent", false, false, response.latencyMs());
        verify(qaMetrics).recordAgentSteps(1);
    }

    @Test
    void run_knowledgeSearchWithNoCitations_refusesEvenIfModelAnswers() {
        StubTool search = new StubTool(KnowledgeSearchTool.NAME, searchJson());
        stubLlm(
                new LlmToolResponse("", List.of(
                        new LlmToolCall("call_1", "knowledge_search", "{\"query\":\"不存在的主题\"}"))),
                new LlmToolResponse("我猜可能是这样。", List.of()));
        AgentService service = service(search);

        AgentResponse response = service.run("不存在的主题是什么", null);

        // 已经查过知识库但没有返回任何引用片段 → 视为无依据 → 拒答（即使模型尝试作答）
        assertThat(response.refused()).isTrue();
        assertThat(response.answer()).isEqualTo(AgentService.REFUSAL_ANSWER);
        assertThat(response.citations()).isEmpty();
        assertThat(response.steps()).hasSize(1);
        assertThat(response.steps().get(0).tool()).isEqualTo("knowledge_search");
        verify(qaMetrics).recordChat("agent", true, false, response.latencyMs());
        verify(qaMetrics).recordAgentSteps(1);
    }

    @Test
    void run_nonKnowledgeToolSuccessButModelRefusalText_refuses() {
        StubTool calculator = new StubTool("calculator", "2");
        stubLlm(
                new LlmToolResponse("", List.of(new LlmToolCall("call_1", "calculator", "{\"expression\":\"1+1\"}"))),
                new LlmToolResponse(AgentService.REFUSAL_ANSWER, List.of()));
        AgentService service = service(calculator);

        AgentResponse response = service.run("1+1 等于几", null);

        // 工具有结果但模型最终只给拒答文本 → 无法给出可信回答 → 仍然拒答
        assertThat(response.refused()).isTrue();
        assertThat(response.answer()).isEqualTo(AgentService.REFUSAL_ANSWER);
        assertThat(response.citations()).isEmpty();
        verify(qaMetrics).recordChat("agent", true, false, response.latencyMs());
        verify(qaMetrics).recordAgentSteps(1);
    }

    @Test
    void run_directFinalAnswerWithoutTools_refuses() {
        StubTool search = new StubTool(KnowledgeSearchTool.NAME, searchJson(cite(101L, "A.md")));
        stubLlm(new LlmToolResponse("你好，我是知识库助手。", List.of()));
        AgentService service = service(search);

        AgentResponse response = service.run("你好", null);

        assertThat(response.refused()).isTrue();
        assertThat(response.answer()).isEqualTo(AgentService.REFUSAL_ANSWER);
        assertThat(response.citations()).isEmpty();
        assertThat(response.steps()).isEmpty();
        assertThat(search.args()).isEmpty();
        assertThat(recordedCalls).hasSize(1);
        verify(qaMetrics).recordChat("agent", true, false, response.latencyMs());
        verify(qaMetrics).recordAgentSteps(0);
    }

    @Test
    void run_finalAnswerWithoutCitationMarkers_appendsSourceList() throws Exception {
        StubTool search = new StubTool(KnowledgeSearchTool.NAME,
                searchJson(cite(101L, "评测体系.md", "指标", "Recall@5 是 0.9")));
        stubLlm(
                new LlmToolResponse("", List.of(
                        new LlmToolCall("call_1", "knowledge_search", "{\"query\":\"Recall@5\"}"))),
                new LlmToolResponse("Recall@5 的取值是 0.9。", List.of()));
        AgentService service = service(search);

        AgentResponse response = service.run("Recall@5 是多少", null);

        assertThat(response.refused()).isFalse();
        assertThat(response.answer()).isEqualTo("Recall@5 的取值是 0.9。\n\n引用来源：[1] 评测体系.md");
        assertThat(response.citations()).hasSize(1);
        verify(qaMetrics).recordChat("agent", false, false, response.latencyMs());
        verify(qaMetrics).recordAgentSteps(1);
    }

    @Test
    void run_modelRefusalTextWithCitations_fallsBackToCitationSummary() throws Exception {
        StubTool search = new StubTool(KnowledgeSearchTool.NAME,
                searchJson(cite(101L, "评测体系.md", "指标", "Recall@5 是 0.9")));
        stubLlm(
                new LlmToolResponse("", List.of(
                        new LlmToolCall("call_1", "knowledge_search", "{\"query\":\"Recall@5\"}"))),
                new LlmToolResponse("知识库中未找到相关内容。", List.of()));
        AgentService service = service(search);

        AgentResponse response = service.run("Recall@5 是多少", null);

        assertThat(response.refused()).isFalse();
        assertThat(response.answer()).startsWith("根据知识库检索结果：");
        assertThat(response.answer()).contains("[1] 评测体系.md · 指标：Recall@5 是 0.9");
        assertThat(response.citations()).hasSize(1);
    }

    // ---------------------------------------------------------------- maxSteps 兜底

    @Test
    void run_maxStepsReachedWithoutFinalText_fallsBackToCitationSummary() throws Exception {
        agentProperties.setMaxSteps(2);
        StubTool search = new StubTool(KnowledgeSearchTool.NAME,
                searchJson(cite(101L, "A.md", "", "内容A")),
                searchJson(cite(102L, "B.md", "", "内容B")));
        stubLlm(
                new LlmToolResponse("", List.of(new LlmToolCall("call_1", "knowledge_search", "{\"query\":\"q1\"}"))),
                new LlmToolResponse("", List.of(new LlmToolCall("call_2", "knowledge_search", "{\"query\":\"q2\"}"))));
        AgentService service = service(search);

        AgentResponse response = service.run("继续检索", null);

        assertThat(response.refused()).isFalse();
        assertThat(response.answer()).startsWith("根据知识库检索结果：");
        assertThat(response.answer()).contains("[1] A.md：内容A", "[2] B.md：内容B");
        assertThat(response.citations()).extracting(ChatCitation::chunkId).containsExactly(101L, 102L);
        assertThat(response.steps()).hasSize(2);
        assertThat(recordedCalls).hasSize(2);
        verify(qaMetrics).recordChat("agent", false, false, response.latencyMs());
        verify(qaMetrics).recordAgentSteps(2);
    }

    @Test
    void run_lastRoundContentWithToolCall_prefersContentWhenCitationsExist() throws Exception {
        agentProperties.setMaxSteps(1);
        StubTool search = new StubTool(KnowledgeSearchTool.NAME,
                searchJson(cite(101L, "A.md", "", "内容A")));
        stubLlm(new LlmToolResponse("初步结论 [1]", List.of(
                new LlmToolCall("call_1", "knowledge_search", "{\"query\":\"q\"}"))));
        AgentService service = service(search);

        AgentResponse response = service.run("问题", null);

        // maxSteps=1 未收敛，但最后一轮已给出含 [1] 的文本 + 已收集到引用 → 采用模型文本
        assertThat(response.refused()).isFalse();
        assertThat(response.answer()).isEqualTo("初步结论 [1]");
        assertThat(response.citations()).hasSize(1);
        assertThat(response.steps()).hasSize(1);
        assertThat(recordedCalls).hasSize(1);
        verify(qaMetrics).recordAgentSteps(1);
    }

    // ---------------------------------------------------------------- 工具错误 / 未知工具 / 非法参数

    @Test
    void run_toolError_isReturnedToModelAndLoopContinues() throws Exception {
        StubTool search = new StubTool(KnowledgeSearchTool.NAME,
                searchJson(cite(101L, "A.md", "标题", "内容")));
        stubLlm(
                new LlmToolResponse("", List.of(
                        new LlmToolCall("call_1", "calculator", "{\"expression\":\"1/0\"}"))),
                new LlmToolResponse("", List.of(
                        new LlmToolCall("call_2", "knowledge_search", "{\"query\":\"q\"}"))),
                new LlmToolResponse("答案是 [1]", List.of()));
        AgentService service = service(new CalculatorTool(), search);

        AgentResponse response = service.run("问题", null);

        assertThat(response.refused()).isFalse();
        assertThat(response.answer()).isEqualTo("答案是 [1]");
        assertThat(response.steps()).hasSize(2);
        AgentStep failedStep = response.steps().get(0);
        assertThat(failedStep.step()).isEqualTo(1);
        assertThat(failedStep.tool()).isEqualTo("calculator");
        assertThat(failedStep.input()).isEqualTo("{\"expression\":\"1/0\"}");
        assertThat(failedStep.output()).startsWith("错误：").contains("除数不能为 0");
        assertThat(response.steps().get(1).tool()).isEqualTo("knowledge_search");

        // 第 2 轮消息里回传了错误文本；第 3 轮包含 assistant(tool_calls) → tool(error) → assistant(tool_calls) → tool
        assertThat(recordedCalls).hasSize(3);
        Map<String, Object> errorToolMessage = recordedCalls.get(1).messages().get(2);
        assertThat(errorToolMessage).containsEntry("role", "tool").containsEntry("tool_call_id", "call_1");
        assertThat((String) errorToolMessage.get("content")).startsWith("错误：").contains("除数不能为 0");
        assertThat(recordedCalls.get(2).messages()).hasSize(5);
        assertThat(recordedCalls.get(2).messages().get(2)).containsEntry("role", "tool");

        verify(qaMetrics).recordChat("agent", false, false, response.latencyMs());
        verify(qaMetrics).recordAgentSteps(2);
    }

    @Test
    void run_unknownTool_isReturnedAsErrorAndRecorded() throws Exception {
        StubTool search = new StubTool(KnowledgeSearchTool.NAME, searchJson(cite(101L, "A.md")));
        stubLlm(
                new LlmToolResponse("", List.of(
                        new LlmToolCall("call_1", "web_search", "{\"q\":\"x\"}"))),
                new LlmToolResponse("", List.of(
                        new LlmToolCall("call_2", "knowledge_search", "{\"query\":\"q\"}"))),
                new LlmToolResponse("答案 [1]", List.of()));
        AgentService service = service(search);

        AgentResponse response = service.run("问题", null);

        assertThat(response.refused()).isFalse();
        AgentStep step1 = response.steps().get(0);
        assertThat(step1.tool()).isEqualTo("web_search");
        assertThat(step1.input()).isEqualTo("{\"q\":\"x\"}");
        assertThat(step1.output()).isEqualTo("错误：未知工具 web_search。可用工具：knowledge_search");
        assertThat(response.steps().get(1).tool()).isEqualTo("knowledge_search");
        assertThat((String) recordedCalls.get(1).messages().get(2).get("content"))
                .isEqualTo("错误：未知工具 web_search。可用工具：knowledge_search");
        verify(qaMetrics).recordAgentSteps(2);
    }

    @Test
    void run_invalidArgumentsJson_parsedAsEmptyArgsAndToolReportsMissingParam() {
        stubLlm(
                new LlmToolResponse("", List.of(
                        new LlmToolCall("call_1", "calculator", "not-json"))),
                new LlmToolResponse("抱歉，无法计算。", List.of()));
        AgentService service = service(new CalculatorTool());

        AgentResponse response = service.run("算一下", null);

        // 参数非法 → 按空参数执行 → calculator 报缺参 → 错误文本回传模型；工具未成功执行且无引用 → 拒答
        assertThat(response.refused()).isTrue();
        assertThat(response.answer()).isEqualTo(AgentService.REFUSAL_ANSWER);
        assertThat(response.steps()).hasSize(1);
        assertThat(response.steps().get(0).input()).isEqualTo("not-json");
        assertThat(response.steps().get(0).output())
                .isEqualTo("错误：calculator 缺少必填参数 expression");
        assertThat(recordedCalls.get(1).messages().get(2)).containsEntry("role", "tool");
        verify(qaMetrics).recordAgentSteps(1);
    }

    @Test
    void run_noRegisteredTools_schemaEmptyAndUnknownToolErrorWithoutAvailableTools() {
        stubLlm(
                new LlmToolResponse("", List.of(
                        new LlmToolCall("call_1", "knowledge_search", "{\"query\":\"q\"}"))),
                new LlmToolResponse("无法回答", List.of()));
        AgentService service = service();

        AgentResponse response = service.run("问题", null);

        assertThat(recordedCalls.get(0).tools()).isEmpty();
        assertThat(response.steps()).hasSize(1);
        assertThat(response.steps().get(0).output())
                .isEqualTo("错误：未知工具 knowledge_search。可用工具：");
        assertThat(response.refused()).isTrue();
    }

    // ---------------------------------------------------------------- 截断 / 真实工具 / topK

    @Test
    void run_toolOutputTruncatedToConfiguredMaxChars() throws Exception {
        agentProperties.setToolOutputMaxChars(10);
        StubTool search = new StubTool(KnowledgeSearchTool.NAME,
                searchJson(cite(101L, "评测体系.md", "指标", "Recall@5 是 0.9")));
        stubLlm(
                new LlmToolResponse("", List.of(
                        new LlmToolCall("call_1", "knowledge_search", "{\"query\":\"q\"}"))),
                new LlmToolResponse("答案 [1]", List.of()));
        AgentService service = service(search);

        AgentResponse response = service.run("问题", null);

        String stepOutput = response.steps().get(0).output();
        assertThat(stepOutput).hasSize(11).endsWith("…").startsWith("{\"query\":\"");
        // 截断只影响 AgentStep 展示；引用收集仍基于完整工具输出
        assertThat(response.citations()).hasSize(1);
        assertThat(response.citations().get(0).chunkId()).isEqualTo(101L);
        assertThat(response.answer()).isEqualTo("答案 [1]");
    }

    @Test
    void run_realCalculatorAndCurrentTimeTools_executeThroughLoop() {
        agentProperties.setMaxSteps(3);
        StubTool unusedSearch = new StubTool(KnowledgeSearchTool.NAME, searchJson(cite(101L, "A.md")));
        stubLlm(
                new LlmToolResponse("", List.of(
                        new LlmToolCall("call_1", "calculator", "{\"expression\":\"(3+5)*2/4\"}"),
                        new LlmToolCall("call_2", "current_time", "{}"))),
                new LlmToolResponse("计算结果是 4。", List.of()));
        AgentService service = service(new CalculatorTool(), new CurrentTimeTool(), unusedSearch);

        AgentResponse response = service.run("(3+5)*2/4 等于几", null);

        // 计算/时间类问题：工具成功执行且模型基于工具结果作答 → 不拒答（citations 为空是正常的）
        assertThat(response.refused()).isFalse();
        assertThat(response.answer()).isEqualTo("计算结果是 4。");
        assertThat(response.citations()).isEmpty();
        assertThat(response.steps()).hasSize(2);
        assertThat(response.steps().get(0).tool()).isEqualTo("calculator");
        assertThat(response.steps().get(0).output()).isEqualTo("4");
        assertThat(response.steps().get(1).tool()).isEqualTo("current_time");
        assertThat(response.steps().get(1).output()).matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}");
        assertThat(unusedSearch.args()).isEmpty();
        verify(qaMetrics).recordChat("agent", false, false, response.latencyMs());
        verify(qaMetrics).recordAgentSteps(2);
    }

    @Test
    void run_requestedTopK_becomesDefaultForSearchToolAndPrompt() throws Exception {
        StubTool search = new StubTool(KnowledgeSearchTool.NAME, searchJson(cite(101L, "A.md")));
        AgentService service = service(search);
        stubLlm(
                new LlmToolResponse("", List.of(
                        new LlmToolCall("call_1", "knowledge_search", "{\"query\":\"q\"}"))),
                new LlmToolResponse("答案 [1]", List.of()));

        service.run("问题一", 7);

        assertThat(((Number) search.args().get(0).get("topK")).intValue()).isEqualTo(7);
        assertThat((String) recordedCalls.get(0).messages().get(0).get("content")).contains("默认返回 7 条");

        // 未指定 topK → 取 app.chat.top-k=5；越界 topK=99 → 夹取到 10
        stubLlm(
                new LlmToolResponse("", List.of(
                        new LlmToolCall("call_1", "knowledge_search", "{\"query\":\"q\"}"))),
                new LlmToolResponse("答案 [1]", List.of()));
        service.run("问题二", null);
        assertThat(((Number) search.args().get(1).get("topK")).intValue()).isEqualTo(5);
        assertThat((String) recordedCalls.get(0).messages().get(0).get("content")).contains("默认返回 5 条");

        stubLlm(
                new LlmToolResponse("", List.of(
                        new LlmToolCall("call_1", "knowledge_search", "{\"query\":\"q\"}"))),
                new LlmToolResponse("答案 [1]", List.of()));
        service.run("问题三", 99);
        assertThat(((Number) search.args().get(2).get("topK")).intValue()).isEqualTo(10);
        assertThat((String) recordedCalls.get(0).messages().get(0).get("content")).contains("默认返回 10 条");
    }

    @Test
    void run_explicitTopKFromModel_isPreserved() throws Exception {
        StubTool search = new StubTool(KnowledgeSearchTool.NAME, searchJson(cite(101L, "A.md")));
        stubLlm(
                new LlmToolResponse("", List.of(
                        new LlmToolCall("call_1", "knowledge_search", "{\"query\":\"q\",\"topK\":3}"))),
                new LlmToolResponse("答案 [1]", List.of()));
        AgentService service = service(search);

        service.run("问题", 8);

        assertThat(((Number) search.args().get(0).get("topK")).intValue()).isEqualTo(3);
    }

    // ---------------------------------------------------------------- 参数校验 / 模型异常

    @Test
    void run_blankQuestion_throws400WithoutCallingLlmOrMetrics() {
        AgentService service = service(new StubTool("calculator", "1"));

        for (String blank : new String[] {null, "", "   "}) {
            assertThatThrownBy(() -> service.run(blank, null))
                    .isInstanceOf(BusinessException.class)
                    .hasMessage("问题不能为空")
                    .satisfies(e -> assertThat(((BusinessException) e).getCode()).isEqualTo(400));
        }
        verifyNoInteractions(llmClient, qaMetrics);
    }

    @Test
    void run_overlongQuestion_throws400WithoutCallingLlmOrMetrics() {
        AgentService service = service(new StubTool("calculator", "1"));

        assertThatThrownBy(() -> service.run("问".repeat(501), null))
                .isInstanceOf(BusinessException.class)
                .hasMessage("问题过长（最多 500 字）")
                .satisfies(e -> assertThat(((BusinessException) e).getCode()).isEqualTo(400));
        verifyNoInteractions(llmClient, qaMetrics);
    }

    @Test
    void run_llmFailureOnFirstRound_refusesGracefully() {
        when(llmClient.completeWithTools(anyString(), anyList(), anyList()))
                .thenThrow(new RuntimeException("llm down"));
        AgentService service = service(new StubTool(KnowledgeSearchTool.NAME, searchJson(cite(101L, "A.md"))));

        AgentResponse response = service.run("问题", null);

        assertThat(response.refused()).isTrue();
        assertThat(response.answer()).isEqualTo(AgentService.REFUSAL_ANSWER);
        assertThat(response.citations()).isEmpty();
        assertThat(response.steps()).isEmpty();
        verify(qaMetrics).recordChat("agent", true, false, response.latencyMs());
        verify(qaMetrics).recordAgentSteps(0);
    }

    @Test
    void run_emptyModelResponse_refusesGracefully() {
        stubLlm(new LlmToolResponse("   ", List.of()));
        AgentService service = service(new StubTool(KnowledgeSearchTool.NAME, searchJson(cite(101L, "A.md"))));

        AgentResponse response = service.run("问题", null);

        assertThat(response.refused()).isTrue();
        assertThat(response.answer()).isEqualTo(AgentService.REFUSAL_ANSWER);
        assertThat(response.steps()).isEmpty();
        assertThat(recordedCalls).hasSize(1);
        verify(qaMetrics).recordAgentSteps(0);
    }

    // ---------------------------------------------------------------- 静态辅助方法

    @Test
    void ensureCitationMarkers_appendsSourceListOnlyWhenMissing() {
        List<ChatCitation> citations = List.of(
                new ChatCitation(1, 101L, 11L, "A.md", 0, "标题", "内容"),
                new ChatCitation(2, 102L, 12L, "B.md", 1, "", "内容2"));

        assertThat(AgentService.ensureCitationMarkers("答案 [2]", citations)).isEqualTo("答案 [2]");
        assertThat(AgentService.ensureCitationMarkers("答案", citations))
                .isEqualTo("答案\n\n引用来源：[1] A.md；[2] B.md");
    }

    @Test
    void buildCitationFallback_formatsEachCitation() {
        List<ChatCitation> citations = List.of(
                new ChatCitation(1, 101L, 11L, "A.md", 0, "标题", "内容"),
                new ChatCitation(2, 102L, 12L, "B.md", 1, "", "内容2"));

        assertThat(AgentService.buildCitationFallback(citations))
                .isEqualTo("根据知识库检索结果：\n[1] A.md · 标题：内容\n[2] B.md：内容2");
    }

    @Test
    void abbreviateAndTruncate_handleEdgeCases() {
        assertThat(AgentService.abbreviate("  a   b\n c  ", 100)).isEqualTo("a b c");
        assertThat(AgentService.abbreviate("abcdef", 3)).isEqualTo("abc…");
        assertThat(AgentService.abbreviate(null, 3)).isEmpty();

        assertThat(AgentService.truncate(null, 5)).isEmpty();
        assertThat(AgentService.truncate("abc", 5)).isEqualTo("abc");
        assertThat(AgentService.truncate("abcdef", 3)).isEqualTo("abc…");
        assertThat(AgentService.truncate("abcdef", 0)).isEqualTo("abcdef");
    }

    @Test
    void run_withoutLlmClient_throws503WithoutCallingToolsOrMetrics() {
        // app.chat.enabled=false 时 Spring 装配拿不到 LlmClient → 请求时返回 503，而不是启动失败
        AgentService service = new AgentService((LlmClient) null, List.of(new StubTool("calculator", "1")),
                objectMapper, chatProperties, agentProperties, qaMetrics);

        assertThatThrownBy(() -> service.run("问题", null))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("大模型服务")
                .satisfies(e -> assertThat(((BusinessException) e).getStatus().value()).isEqualTo(503));
        verifyNoInteractions(qaMetrics);
    }

    @Test
    void buildInitialUserPrompt_containsQuestionAndTopK() {
        assertThat(AgentService.buildInitialUserPrompt("问题", 7))
                .contains("用户问题：问题", "knowledge_search", "默认返回 7 条");
    }

    // ---------------------------------------------------------------- helpers

    private AgentService service(AgentTool... tools) {
        return new AgentService(llmClient, List.of(tools), objectMapper, chatProperties, agentProperties, qaMetrics);
    }

    /** 预置模型返回队列，并记录每次调用入参快照（messages 为可变列表，必须拷贝）。 */
    private void stubLlm(LlmToolResponse... replies) {
        queuedResponses.clear();
        recordedCalls.clear();
        queuedResponses.addAll(Arrays.asList(replies));
        // 用 doAnswer 而不是 when(...).thenAnswer(...)：同一测试内多次重新 stub 时，
        // when(mock.method(...)) 本身会触发上一次的 thenAnswer（消耗队列），doAnswer 不会调用 mock。
        doAnswer(invocation -> {
            String systemPrompt = invocation.getArgument(0);
            List<Map<String, Object>> messages = invocation.getArgument(1);
            List<Map<String, Object>> tools = invocation.getArgument(2);
            recordedCalls.add(new LlmCall(systemPrompt, new ArrayList<>(messages), new ArrayList<>(tools)));
            if (queuedResponses.isEmpty()) {
                throw new IllegalStateException("没有更多预置的模型返回");
            }
            return queuedResponses.poll();
        }).when(llmClient).completeWithTools(anyString(), anyList(), anyList());
    }

    /** 一次 completeWithTools 调用的入参快照。 */
    private record LlmCall(String systemPrompt,
                           List<Map<String, Object>> messages,
                           List<Map<String, Object>> tools) {
    }

    private record Cite(long chunkId, long documentId, String documentName, String heading, String content) {
    }

    private static Cite cite(long chunkId, String documentName) {
        return cite(chunkId, documentName, "标题", "内容" + chunkId);
    }

    private static Cite cite(long chunkId, String documentName, String heading, String content) {
        return new Cite(chunkId, chunkId + 1000, documentName, heading, content);
    }

    /** 构造与 KnowledgeSearchTool 输出同结构的 JSON（index 从 1 开始）。 */
    private String searchJson(Cite... cites) {
        List<Map<String, Object>> citations = new ArrayList<>();
        StringBuilder summary = new StringBuilder();
        int index = 1;
        for (Cite cite : cites) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("index", index);
            item.put("chunkId", cite.chunkId());
            item.put("documentId", cite.documentId());
            item.put("documentName", cite.documentName());
            item.put("chunkIndex", 0);
            item.put("heading", cite.heading());
            item.put("content", cite.content());
            citations.add(item);
            summary.append('[').append(index).append("] ").append(cite.documentName());
            if (!cite.heading().isEmpty()) {
                summary.append(" · ").append(cite.heading());
            }
            summary.append("：").append(cite.content()).append('\n');
            index++;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("query", "q");
        payload.put("total", citations.size());
        payload.put("citations", citations);
        payload.put("summary", summary.toString().trim());
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 可控工具：按预置 outputs 依次返回（只剩一个时重复返回），并记录每次入参。
     * name=knowledge_search 时输出需为 searchJson 结构，交给 AgentService 收集引用。
     */
    private static final class StubTool implements AgentTool {

        private final String name;
        private final List<String> outputs;
        private final List<Map<String, Object>> args = new ArrayList<>();

        StubTool(String name, String... outputs) {
            this.name = name;
            this.outputs = new ArrayList<>(Arrays.asList(outputs));
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String description() {
            return name + " 测试工具";
        }

        @Override
        public Map<String, Object> parametersSchema() {
            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("type", "object");
            schema.put("properties", Map.of());
            return schema;
        }

        @Override
        public String execute(Map<String, Object> input) {
            args.add(new LinkedHashMap<>(input));
            if (outputs.isEmpty()) {
                return "";
            }
            if (outputs.size() > 1) {
                return outputs.remove(0);
            }
            return outputs.get(0);
        }

        List<Map<String, Object>> args() {
            return args;
        }
    }
}
