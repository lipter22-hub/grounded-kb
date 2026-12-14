package com.zhiyuan.kb.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.agent.tools.AgentTool;
import com.zhiyuan.kb.agent.tools.KnowledgeSearchTool;
import com.zhiyuan.kb.chat.ChatCitation;
import com.zhiyuan.kb.chat.LlmClient;
import com.zhiyuan.kb.chat.LlmToolCall;
import com.zhiyuan.kb.chat.LlmToolResponse;
import com.zhiyuan.kb.chat.QuestionValidator;
import com.zhiyuan.kb.common.exception.BusinessException;
import com.zhiyuan.kb.config.ChatProperties;
import com.zhiyuan.kb.metrics.QaMetrics;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 轻量 Agent 工具调用模式（ReAct 风格的多轮 function calling 循环）。
 *
 * <p><b>循环流程：</b></p>
 * <pre>
 * messages = [user: 问题 + 工具使用要求]
 * for round in 1..maxSteps:
 *   response = llm.completeWithTools(SYSTEM_PROMPT, messages, toolsSchema)
 *   if response.content 非空: finalContent = response.content
 *   if 没有 toolCalls: 结束（已有最终回答）
 *   追加 assistant(tool_calls) 消息
 *   for each toolCall:
 *     执行工具（未知工具/异常 → 错误文本回传给模型，不中断循环）
 *     knowledge_search 的结果：解析 citations，按首次出现顺序重编号 1..n 并改写工具输出给模型
 *     记录 AgentStep（output 截断到 toolOutputMaxChars）
 *     追加 tool(tool_call_id, content) 消息
 * 兜底：达到 maxSteps 仍未收敛 → 优先用最后一次模型文本（若含引用/非拒答），否则用已收集的引用片段生成回答（或拒答）
 * </pre>
 *
 * <p><b>引用收集：</b>只收集 {@code knowledge_search} 返回的 citations；多次检索按 chunkId 去重、
 * 按首次出现顺序全局编号 1..n，并把重编号后的 JSON 回传给模型，因此模型回答中的 {@code [n]}
 * 与 {@link AgentResponse#citations()} 的 index 一一对应。</p>
 *
 * <p><b>拒答判定：</b>分三种情况：</p>
 * <ul>
 *   <li>收集到知识库引用片段（{@code citations} 非空）→ {@code refused=false}，回答为模型最终文本
 *       （若模型最终文本不含 [n] 引用标记，则追加「引用来源：[n] 文档名」保证引用可追溯；
 *       若模型未给出有效最终文本或只给拒答文本，则用引用片段摘要兜底生成回答）；</li>
 *   <li>没有知识库引用，但调用了 calculator / current_time 等非检索工具且执行成功，模型也给出了
 *       有效最终文本 → {@code refused=false}，回答为模型最终文本（{@code citations} 为空，
 *       这类问题是工具计算/查询，不需要知识库依据）；</li>
 *   <li>其余情况（未调用任何工具直接作答、knowledge_search 未返回任何引用、所有工具都失败、
 *       模型未给出有效文本）→ {@code refused=true}，回答固定为「知识库中未找到相关内容。」，
 *       避免无依据回答。</li>
 * </ul>
 */
@Service
@ConditionalOnProperty(prefix = "app.agent", name = "enabled", havingValue = "true", matchIfMissing = true)
public class AgentService {

    private static final Logger log = LoggerFactory.getLogger(AgentService.class);

    /** 拒答文案（与问答链路一致）。 */
    public static final String REFUSAL_ANSWER = "知识库中未找到相关内容。";

    /** 未配置 topK 时的默认引用条数。 */
    private static final int DEFAULT_TOP_K = 5;

    /** topK 上限（与问答链路一致）。 */
    private static final int MAX_TOP_K = 10;

    /** maxSteps 兜底默认值与上限（防止配置失误导致无限循环/超长耗时）。 */
    private static final int DEFAULT_MAX_STEPS = 4;
    private static final int MAX_ALLOWED_STEPS = 20;

    /** 工具输出截断默认值（配置非法时使用）。 */
    private static final int DEFAULT_TOOL_OUTPUT_MAX_CHARS = 300;

    /** 兜底回答中每个引用片段的摘要最大字符数。 */
    private static final int FALLBACK_SEGMENT_CHARS = 160;

    /** 判断回答中是否已含 [n] 引用标记。 */
    private static final Pattern CITATION_MARKER = Pattern.compile("\\[\\d+\\]");

    /** 工具名：知识库检索（AgentService 用它识别需要收集引用的工具结果）。 */
    private static final String KNOWLEDGE_SEARCH_TOOL = KnowledgeSearchTool.NAME;

    /** Agent 系统提示词：说明工具用途、引用规则与拒答口径。 */
    private static final String SYSTEM_PROMPT = """
            你是「知源知识库」的 Agent 问答助手，可以调用工具完成用户问题。
            可用工具：
            - knowledge_search：检索知识库文档片段，返回带 [n] 编号的引用与摘要；
            - calculator：计算四则运算表达式；
            - current_time：获取当前时间（Asia/Shanghai）。
            规则：
            1. 涉及知识库事实的问题，必须先调用 knowledge_search 获取资料，再只依据检索到的资料回答，不得编造；
            2. 引用资料时在回答中用 [n] 标注来源，n 必须是 knowledge_search 返回的 citations.index，可以引用多条；
            3. 检索结果不足以回答时，直接回答「知识库中未找到相关内容。」；
            4. 计算、查当前时间等请求可调用对应工具；工具返回错误时可修正参数重试；
            5. 用简洁中文回答，先给结论再给依据。
            """;

    private final LlmClient llmClient;

    /** 已注册工具：name → 工具实现（保序，schema 顺序与注册顺序一致，便于测试/调试）。 */
    private final Map<String, AgentTool> tools;

    private final ObjectMapper objectMapper;
    private final ChatProperties chatProperties;
    private final AgentProperties agentProperties;
    private final QaMetrics qaMetrics;

    /**
     * Spring 装配构造器：{@link LlmClient} 用 {@link ObjectProvider} 延迟解析，避免
     * {@code app.chat.enabled=false}（无大模型 Bean，如检索/文档/限流集成测试与离线部署）时
     * 整个应用上下文启动失败；真正收到 Agent 请求时才返回 503 业务异常。
     */
    @Autowired
    public AgentService(ObjectProvider<LlmClient> llmClientProvider,
                        List<AgentTool> tools,
                        ObjectMapper objectMapper,
                        ChatProperties chatProperties,
                        AgentProperties agentProperties,
                        QaMetrics qaMetrics) {
        this(llmClientProvider == null ? null : llmClientProvider.getIfAvailable(),
                tools, objectMapper, chatProperties, agentProperties, qaMetrics);
    }

    /** 单元测试直接注入 {@link LlmClient} 的构造器（可传 null 模拟未配置大模型）。 */
    public AgentService(LlmClient llmClient,
                        List<AgentTool> tools,
                        ObjectMapper objectMapper,
                        ChatProperties chatProperties,
                        AgentProperties agentProperties,
                        QaMetrics qaMetrics) {
        this.llmClient = llmClient;
        this.tools = toToolMap(tools);
        this.objectMapper = objectMapper;
        this.chatProperties = chatProperties;
        this.agentProperties = agentProperties == null ? new AgentProperties() : agentProperties;
        this.qaMetrics = qaMetrics;
    }

    /** 工具列表 → 有序 name→tool 映射（忽略 null 与空名字）。 */
    private static Map<String, AgentTool> toToolMap(List<AgentTool> tools) {
        Map<String, AgentTool> map = new LinkedHashMap<>();
        if (tools != null) {
            for (AgentTool tool : tools) {
                if (tool != null && StringUtils.hasText(tool.name())) {
                    map.put(tool.name(), tool);
                }
            }
        }
        return map;
    }

    /**
     * 执行一次 Agent 问答。
     *
     * @param rawQuestion 用户问题（trim 后不能为空，最长 500 字；空/超长抛 400 业务异常）
     * @param topK        期望引用条数（可选；未指定时取 app.chat.top-k，越界夹取到 1~10）
     * @return Agent 问答结果（answer/refused/citations/steps/latencyMs）
     */
    public AgentResponse run(String rawQuestion, Integer topK) {
        long startedAt = System.nanoTime();
        String question = QuestionValidator.validate(rawQuestion);
        int limit = clampTopK(topK);
        int maxSteps = effectiveMaxSteps();
        int toolOutputMaxChars = effectiveToolOutputMaxChars();
        if (llmClient == null) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Agent 模式不可用：未启用大模型服务（app.chat.enabled=false）");
        }

        // 对话消息（OpenAI 兼容格式）：user → assistant(tool_calls) → tool → ... → assistant(content)
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(message("user", buildInitialUserPrompt(question, limit)));
        List<Map<String, Object>> toolsSchema = buildToolsSchema();

        List<AgentStep> steps = new ArrayList<>();
        // 引用收集：chunkId → 全局引用编号；编号 → ChatCitation（按首次出现顺序 1..n）
        Map<Long, Integer> indexByChunkId = new LinkedHashMap<>();
        Map<Integer, ChatCitation> citationByIndex = new LinkedHashMap<>();
        String finalContent = "";
        // 是否有非检索类工具（calculator/current_time 等）成功执行：这类工具的结果本身就是依据，
        // 不需要知识库 citation，因此允许在无 citation 时正常返回模型最终文本。
        boolean nonKnowledgeToolSucceeded = false;

        for (int round = 1; round <= maxSteps; round++) {
            LlmToolResponse response;
            try {
                response = llmClient.completeWithTools(SYSTEM_PROMPT, messages, toolsSchema);
            } catch (Exception e) {
                log.warn("Agent 第 {} 轮调用大模型失败，结束工具循环: {}", round, e.getMessage());
                break;
            }
            if (response == null || (!response.hasToolCalls() && !StringUtils.hasText(response.content()))) {
                log.warn("Agent 第 {} 轮模型未返回有效内容，结束工具循环", round);
                break;
            }
            if (StringUtils.hasText(response.content())) {
                finalContent = response.content().trim();
            }
            if (!response.hasToolCalls()) {
                break;
            }

            // 把 assistant 的 tool_calls 按 OpenAI 兼容格式追加回对话（下一轮模型据此理解上下文）
            messages.add(assistantToolCallMessage(response));

            for (LlmToolCall call : response.toolCalls()) {
                Map<String, Object> args = parseArguments(call.arguments());
                AgentTool tool = tools.get(call.name());
                String output;
                if (tool == null) {
                    output = "错误：未知工具 " + call.name() + "。可用工具：" + String.join("、", tools.keySet());
                } else {
                    if (KNOWLEDGE_SEARCH_TOOL.equals(call.name()) && args.get("topK") == null) {
                        // 模型没指定 topK 时，用请求里的 topK 作为默认引用条数
                        args.put("topK", limit);
                    }
                    try {
                        output = tool.execute(args);
                    } catch (Exception e) {
                        output = "错误：" + errorMessage(e);
                    }
                }
                if (output == null) {
                    output = "";
                }
                boolean toolFailed = output.startsWith("错误：");
                if (KNOWLEDGE_SEARCH_TOOL.equals(call.name()) && !toolFailed) {
                    // 解析 citations、全局重编号，并改写返回给模型的工具输出（让 [n] 与最终引用一致）
                    output = collectKnowledgeCitations(output, citationByIndex, indexByChunkId);
                } else if (tool != null && !KNOWLEDGE_SEARCH_TOOL.equals(call.name()) && !toolFailed) {
                    nonKnowledgeToolSucceeded = true;
                }
                steps.add(new AgentStep(steps.size() + 1, call.name(),
                        call.arguments() == null ? "" : call.arguments(),
                        truncate(output, toolOutputMaxChars)));
                messages.add(toolResultMessage(call.id(), output));
            }
        }

        List<ChatCitation> citations = List.copyOf(citationByIndex.values());
        boolean refused;
        String answer;
        boolean hasUsableFinalText = StringUtils.hasText(finalContent) && !isRefusalText(finalContent);
        if (!citations.isEmpty()) {
            refused = false;
            String candidate;
            // 优先采用模型最后一次给出的有效文本（即使最后一轮同时请求了工具、已达到 maxSteps 未收敛），
            // 模型只给拒答文本或从未给出文本时，才用已收集的引用片段兜底生成回答。
            if (hasUsableFinalText) {
                candidate = finalContent;
            } else {
                // 达到 maxSteps 未收敛 / 模型只给拒答或空文本 → 用已检索到的引用片段兜底生成回答
                candidate = buildCitationFallback(citations);
            }
            answer = ensureCitationMarkers(candidate, citations);
        } else if (nonKnowledgeToolSucceeded && hasUsableFinalText) {
            // 计算/时间类问题：工具已给出结果，模型基于工具结果作答 → 不算拒答（citations 为空）
            refused = false;
            answer = finalContent;
        } else {
            // 没有任何知识库引用片段、也没有可用的非检索工具结果 → 拒答（固定文案，避免无依据回答）
            refused = true;
            answer = REFUSAL_ANSWER;
        }

        long latencyMs = elapsedMillis(startedAt);
        qaMetrics.recordChat("agent", refused, false, latencyMs);
        qaMetrics.recordAgentSteps(steps.size());
        log.info("Agent 问答完成 question={} refused={} citations={} steps={} latencyMs={}",
                question, refused, citations.size(), steps.size(), latencyMs);
        return new AgentResponse(answer, refused, citations, steps, latencyMs);
    }

    // ================================================================ 提示词与工具 Schema

    /** 首条用户消息：问题 + 工具使用/引用要求。 */
    static String buildInitialUserPrompt(String question, int topK) {
        return "用户问题：" + question + "\n\n"
                + "请按需调用工具后回答：涉及知识库内容时先调用 knowledge_search 检索资料；"
                + "引用资料时用 [n] 标注（n 为检索结果中的 citations.index）；"
                + "knowledge_search 未指定 topK 时默认返回 " + topK + " 条。";
    }

    /** 组装 OpenAI 兼容的 tools 参数：[{type:function, function:{name, description, parameters}}]。 */
    private List<Map<String, Object>> buildToolsSchema() {
        List<Map<String, Object>> schemas = new ArrayList<>(tools.size());
        for (AgentTool tool : tools.values()) {
            Map<String, Object> function = new LinkedHashMap<>();
            function.put("name", tool.name());
            function.put("description", tool.description());
            function.put("parameters", tool.parametersSchema());
            Map<String, Object> wrapper = new LinkedHashMap<>();
            wrapper.put("type", "function");
            wrapper.put("function", function);
            schemas.add(wrapper);
        }
        return schemas;
    }

    // ================================================================ 引用收集与兜底

    /**
     * 解析 knowledge_search 的 JSON 输出：收集 citations（按 chunkId 去重、全局顺序编号 1..n），
     * 并把重编号后的 citations/summary 重新序列化，作为回传给模型的工具输出。
     * 解析失败时原样返回、不收集引用（不中断 Agent 循环）。
     */
    private String collectKnowledgeCitations(String output, Map<Integer, ChatCitation> citationByIndex,
                                             Map<Long, Integer> indexByChunkId) {
        try {
            JsonNode root = objectMapper.readTree(output);
            if (root == null || !root.path("citations").isArray()) {
                return output;
            }
            List<Map<String, Object>> rewritten = new ArrayList<>();
            StringBuilder summary = new StringBuilder();
            int position = 0;
            for (JsonNode node : root.path("citations")) {
                position++;
                boolean hasChunkId = node.path("chunkId").isNumber();
                long chunkId = hasChunkId ? node.path("chunkId").asLong() : -position;
                Integer index = indexByChunkId.get(chunkId);
                if (index == null) {
                    index = indexByChunkId.size() + 1;
                    indexByChunkId.put(chunkId, index);
                }
                String documentName = text(node, "documentName");
                String heading = text(node, "heading");
                String content = text(node, "content");
                if (!citationByIndex.containsKey(index)) {
                    Long documentId = node.path("documentId").isNumber() ? node.path("documentId").asLong() : null;
                    Integer chunkIndex = node.path("chunkIndex").isNumber() ? node.path("chunkIndex").asInt() : null;
                    citationByIndex.put(index, new ChatCitation(index, hasChunkId ? chunkId : null, documentId,
                            documentName, chunkIndex, heading, content));
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("index", index);
                item.put("chunkId", hasChunkId ? chunkId : null);
                item.put("documentId", node.path("documentId").isNumber() ? node.path("documentId").asLong() : null);
                item.put("documentName", documentName);
                item.put("chunkIndex", node.path("chunkIndex").isNumber() ? node.path("chunkIndex").asInt() : null);
                item.put("heading", heading);
                item.put("content", content);
                rewritten.add(item);

                summary.append('[').append(index).append("] ").append(documentName);
                if (StringUtils.hasText(heading)) {
                    summary.append(" · ").append(heading);
                }
                summary.append("：").append(abbreviate(content, 120)).append('\n');
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("query", text(root, "query"));
            payload.put("total", rewritten.size());
            payload.put("citations", rewritten);
            payload.put("summary", summary.toString().trim());
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            log.warn("解析 knowledge_search 结果失败，按原始输出回传: {}", e.getMessage());
            return output;
        }
    }

    /** 用已收集的引用片段拼一个兜底回答（含 [n] 标记，保证可追溯）。 */
    static String buildCitationFallback(List<ChatCitation> citations) {
        StringBuilder answer = new StringBuilder("根据知识库检索结果：\n");
        for (ChatCitation citation : citations) {
            answer.append('[').append(citation.index()).append("] ").append(citation.documentName());
            if (StringUtils.hasText(citation.heading())) {
                answer.append(" · ").append(citation.heading());
            }
            answer.append("：").append(abbreviate(citation.content(), FALLBACK_SEGMENT_CHARS)).append('\n');
        }
        return answer.toString().trim();
    }

    /** 保证最终回答含 [n] 引用标记：没有则追加「引用来源：[n] 文档名；…」。 */
    static String ensureCitationMarkers(String answer, List<ChatCitation> citations) {
        if (CITATION_MARKER.matcher(answer).find()) {
            return answer;
        }
        StringBuilder marked = new StringBuilder(answer);
        marked.append("\n\n引用来源：");
        for (int i = 0; i < citations.size(); i++) {
            if (i > 0) {
                marked.append("；");
            }
            ChatCitation citation = citations.get(i);
            marked.append('[').append(citation.index()).append("] ").append(citation.documentName());
        }
        return marked.toString();
    }

    private static boolean isRefusalText(String answer) {
        return answer != null && answer.contains(REFUSAL_ANSWER);
    }

    // ================================================================ 消息/参数/截断工具

    private static Map<String, Object> message(String role, String content) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", role);
        message.put("content", content);
        return message;
    }

    /** assistant 消息：content + tool_calls（OpenAI 兼容格式）。 */
    private static Map<String, Object> assistantToolCallMessage(LlmToolResponse response) {
        List<Map<String, Object>> toolCalls = new ArrayList<>();
        for (LlmToolCall call : response.toolCalls()) {
            Map<String, Object> function = new LinkedHashMap<>();
            function.put("name", call.name());
            function.put("arguments", call.arguments() == null ? "{}" : call.arguments());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", call.id());
            item.put("type", "function");
            item.put("function", function);
            toolCalls.add(item);
        }
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "assistant");
        message.put("content", response.content() == null ? "" : response.content());
        message.put("tool_calls", toolCalls);
        return message;
    }

    /** tool 消息：tool_call_id + 工具输出文本。 */
    private static Map<String, Object> toolResultMessage(String toolCallId, String content) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "tool");
        message.put("tool_call_id", toolCallId);
        message.put("content", content);
        return message;
    }

    /** 解析模型给出的 arguments JSON；空/非法 JSON 按空参数处理（由工具自己报缺参错误）。 */
    private Map<String, Object> parseArguments(String arguments) {
        if (!StringUtils.hasText(arguments)) {
            return new LinkedHashMap<>();
        }
        try {
            JsonNode node = objectMapper.readTree(arguments);
            if (node == null || !node.isObject()) {
                return new LinkedHashMap<>();
            }
            Map<String, Object> args = objectMapper.convertValue(node, new TypeReference<Map<String, Object>>() {
            });
            return args == null ? new LinkedHashMap<>() : args;
        } catch (Exception e) {
            log.debug("工具参数不是合法 JSON，按空参数处理: {}", arguments);
            return new LinkedHashMap<>();
        }
    }

    private static String text(JsonNode node, String field) {
        return node.hasNonNull(field) ? node.get(field).asText("") : "";
    }

    private static String errorMessage(Exception e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }

    /** 摘要压缩：合并空白后截断到 maxChars 个字符（超长以 … 结尾）。 */
    static String abbreviate(String text, int maxChars) {
        String normalized = text == null ? "" : text.replaceAll("\\s+", " ").trim();
        if (normalized.length() <= maxChars) {
            return normalized;
        }
        return normalized.substring(0, maxChars) + "…";
    }

    /** 步骤输出截断：超过 maxChars 时截断并以 … 结尾（结果长度为 maxChars + 1）。 */
    static String truncate(String text, int maxChars) {
        if (text == null) {
            return "";
        }
        if (maxChars <= 0 || text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars) + "…";
    }

    private int clampTopK(Integer topK) {
        int configured = chatProperties == null || chatProperties.getTopK() <= 0
                ? DEFAULT_TOP_K : chatProperties.getTopK();
        int actual = topK == null ? configured : topK;
        return Math.max(1, Math.min(MAX_TOP_K, actual));
    }

    private int effectiveMaxSteps() {
        int configured = agentProperties.getMaxSteps();
        if (configured <= 0) {
            return DEFAULT_MAX_STEPS;
        }
        return Math.min(configured, MAX_ALLOWED_STEPS);
    }

    private int effectiveToolOutputMaxChars() {
        int configured = agentProperties.getToolOutputMaxChars();
        return configured > 0 ? configured : DEFAULT_TOOL_OUTPUT_MAX_CHARS;
    }

    private static long elapsedMillis(long startedAtNanos) {
        return (System.nanoTime() - startedAtNanos) / 1_000_000;
    }
}
