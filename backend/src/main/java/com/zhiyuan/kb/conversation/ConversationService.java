package com.zhiyuan.kb.conversation;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.chat.ChatCitation;
import com.zhiyuan.kb.chat.LlmClient;
import com.zhiyuan.kb.common.exception.BusinessException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 多轮会话服务：会话创建/加载、历史拼装、消息追加与超长历史摘要。
 *
 * <p><b>在问答链路里的位置：</b></p>
 * <pre>
 * 请求带 conversationId
 *   │ getOrCreate：存在则复用，不存在/非法/已失效则新建（返回新 id）
 *   │ loadHistory：summary + 最近 maxHistoryMessages 条消息 → historyPrompt
 *   │ （ChatService 用 historyPrompt 做问题改写、拼 answer prompt、做缓存键）
 *   │ append：问答结束后写入 user/assistant 两条消息（失败只记日志，不影响主流程）
 *   │ maybeSummarize：未摘要消息 ≥ summaryThreshold 时，把较早消息压缩成摘要（保留最后 summaryKeep 条）
 *   ▼
 * GET /api/conversations/{id} → ConversationDetail（刷新页面/换设备后恢复聊天记录）
 * </pre>
 *
 * <p><b>降级策略：</b>摘要/追加失败只记日志不抛错；大模型未启用（app.chat.enabled=false）时
 * 历史照常读写，只是不生成摘要（摘要失败不影响问答主流程）。</p>
 */
@Service
public class ConversationService {

    private static final Logger log = LoggerFactory.getLogger(ConversationService.class);

    /** 历史消息条数硬上限：配置再大也不会把过多历史塞进 prompt。 */
    static final int MAX_HISTORY_HARD_LIMIT = 50;

    /** 摘要输入文本上限（字符），防止一次摘要把超长历史全塞给大模型。 */
    static final int MAX_SUMMARY_INPUT_CHARS = 8000;

    /** 摘要系统提示词：只输出摘要正文，保留关键事实与未解决问题。 */
    static final String SUMMARY_SYSTEM_PROMPT = """
            你是对话摘要助手。请把「已有摘要」和「新增对话」合并成一段简洁的中文摘要，用于后续多轮问答的上下文。
            要求：
            1. 保留用户的问题意图、关键事实、结论、引用到的文档名与尚未解决的问题；
            2. 不要编造对话中没有的信息；
            3. 只输出摘要正文，不要输出「摘要：」等前缀，不要输出解释，控制在 300 字以内。
            """;

    /** 历史摘要 prompt 中「用户/助手」的角色前缀。 */
    private static final String ROLE_USER = "用户";
    private static final String ROLE_ASSISTANT = "助手";

    private final ConversationRepository repository;
    private final ConversationProperties properties;
    private final ObjectMapper objectMapper;

    /**
     * 大模型客户端（可选）：app.chat.enabled=false 时上下文里没有 LlmClient，
     * 此时历史读写照常工作，只是跳过摘要生成，避免会话服务强依赖大模型。
     */
    private final Optional<LlmClient> llmClient;

    public ConversationService(ConversationRepository repository,
                               ConversationProperties properties,
                               ObjectMapper objectMapper,
                               Optional<LlmClient> llmClient) {
        this.repository = repository;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.llmClient = llmClient == null ? Optional.empty() : llmClient;
    }

    /** 多轮会话总开关（app.conversation.enabled）。 */
    public boolean isEnabled() {
        return properties.isEnabled();
    }

    /** 是否开启 Query Rewrite（app.conversation.rewrite-enabled）。 */
    public boolean isRewriteEnabled() {
        return properties.isEnabled() && properties.isRewriteEnabled();
    }

    /**
     * 获取或创建会话：conversationId 可解析且会话存在则复用；否则（不存在/非法/空）新建一个会话。
     *
     * <p>注意：会话功能开启时 ChatService 每次问答都会调用本方法（未带/非法 id 传 null 或原串，由本方法新建）；
     * 只有会话功能关闭（单轮问答）时才不会创建会话。</p>
     *
     * @param conversationId 请求里的会话 id（字符串形式，允许 null/空白/非法）
     * @return 会话 id；app.conversation.enabled=false 时返回 null
     */
    public Long getOrCreate(String conversationId) {
        if (!properties.isEnabled()) {
            return null;
        }
        long parsed = parseConversationId(conversationId);
        if (parsed > 0) {
            try {
                if (repository.findConversation(parsed).isPresent()) {
                    return parsed;
                }
            } catch (Exception e) {
                log.warn("查询会话失败，将创建新会话 conversationId={}: {}", conversationId, e.getMessage());
            }
            log.warn("会话不存在或已失效，创建新会话 conversationId={}", conversationId);
        } else if (StringUtils.hasText(conversationId)) {
            log.warn("非法 conversationId={}，创建新会话", conversationId);
        }
        Long created = repository.createConversation();
        if (created == null) {
            throw new IllegalStateException("创建会话失败：未返回会话 id");
        }
        return created;
    }

    /**
     * 加载会话历史：摘要 + 最近 maxHistoryMessages 条未摘要消息，并拼成 historyPrompt。
     *
     * @param conversationId 会话 id
     * @return 历史；会话不存在时返回空历史（不抛错）
     */
    public ConversationHistory loadHistory(long conversationId) {
        if (!properties.isEnabled()) {
            return new ConversationHistory(null, List.of(), "");
        }
        ConversationRow conversation = repository.findConversation(conversationId).orElse(null);
        if (conversation == null) {
            return new ConversationHistory(null, List.of(), "");
        }
        String summary = trimToNull(conversation.summary());
        List<MessageRow> pending = repository.listMessagesAfter(conversationId, conversation.summarizedUntil());
        int maxMessages = clampMaxHistoryMessages(properties.getMaxHistoryMessages());
        List<MessageRow> recent = pending.size() <= maxMessages
                ? List.copyOf(pending)
                : List.copyOf(pending.subList(pending.size() - maxMessages, pending.size()));
        String historyPrompt = buildHistoryPrompt(summary, recent);
        return new ConversationHistory(summary, recent, historyPrompt);
    }

    /**
     * 追加一轮问答（user 问题 + assistant 回答/引用，不带元数据）。
     *
     * <p>等同于 {@code append(conversationId, userQuestion, answer, citations, null, null, null)}。</p>
     */
    public void append(long conversationId, String userQuestion, String answer, List<ChatCitation> citations) {
        append(conversationId, userQuestion, answer, citations, null, null, null);
    }

    /**
     * 追加一轮问答（带拒绝/缓存/改写元数据，供 GET /api/conversations/{id} 还原前端展示）。
     *
     * <p><b>失败不影响主流程：</b>任何数据库/序列化异常都在这里吞掉并记日志，问答结果照常返回。</p>
     *
     * @param conversationId 会话 id
     * @param userQuestion   用户原问题（trim 后）
     * @param answer         助手回答（拒答时为固定拒答文案）
     * @param citations      引用列表（可为空列表/null）
     * @param refused        是否拒答（null 表示不记录，兼容旧调用）
     * @param cached         是否命中缓存（null 表示不记录，兼容旧调用）
     * @param rewrittenQuery 改写后的问题（null/空白表示未改写）
     */
    public void append(long conversationId, String userQuestion, String answer, List<ChatCitation> citations,
                       Boolean refused, Boolean cached, String rewrittenQuery) {
        if (!properties.isEnabled()) {
            return;
        }
        try {
            repository.appendMessage(conversationId, "user", userQuestion == null ? "" : userQuestion, null);
            String citationsJson = serializeCitations(citations, refused, cached, rewrittenQuery);
            repository.appendMessage(conversationId, "assistant", answer == null ? "" : answer, citationsJson);
            repository.touch(conversationId);
        } catch (Exception e) {
            // 会话写入失败不能影响问答主流程：只记日志
            log.warn("写入会话消息失败（不影响问答主流程）conversationId={}: {}", conversationId, e.getMessage());
        }
    }

    /**
     * 按需生成历史摘要：未摘要消息数 ≥ summaryThreshold 时，把较早的消息（保留最后 summaryKeep 条原文）
     * 交给大模型压缩成摘要，并推进 summarized_until 游标。
     *
     * <p>失败（大模型异常/返回空/数据库异常/未启用大模型）只记日志，不抛错。</p>
     *
     * @param conversationId 会话 id
     */
    public void maybeSummarize(long conversationId) {
        if (!properties.isEnabled()) {
            return;
        }
        try {
            ConversationRow conversation = repository.findConversation(conversationId).orElse(null);
            if (conversation == null) {
                return;
            }
            List<MessageRow> pending = repository.listMessagesAfter(conversationId, conversation.summarizedUntil());
            int threshold = clampSummaryThreshold(properties.getSummaryThreshold());
            if (pending.size() < threshold) {
                return;
            }
            int keep = clampSummaryKeep(properties.getSummaryKeep(), threshold);
            int summarizeCount = pending.size() - keep;
            if (summarizeCount <= 0) {
                return;
            }
            List<MessageRow> toSummarize = pending.subList(0, summarizeCount);
            LlmClient client = llmClient.orElse(null);
            if (client == null) {
                log.warn("未启用大模型，跳过会话摘要 conversationId={} pending={}", conversationId, pending.size());
                return;
            }
            String input = buildSummaryInput(conversation.summary(), toSummarize);
            String summary = client.complete(SUMMARY_SYSTEM_PROMPT, input);
            if (!StringUtils.hasText(summary)) {
                log.warn("会话摘要为空，跳过更新 conversationId={}", conversationId);
                return;
            }
            long summarizedUntil = toSummarize.get(toSummarize.size() - 1).id();
            repository.updateSummary(conversationId, summary.trim(), summarizedUntil);
            log.info("会话摘要已更新 conversationId={} summarizedUntil={} summarizedMessages={}",
                    conversationId, summarizedUntil, toSummarize.size());
        } catch (Exception e) {
            // 摘要失败不影响问答主流程
            log.warn("会话摘要生成失败（忽略，不影响问答）conversationId={}: {}", conversationId, e.getMessage());
        }
    }

    /**
     * 查询会话详情（历史消息 + 引用/拒答/缓存/改写元数据），供前端刷新页面后恢复聊天记录。
     *
     * @param conversationId 会话 id
     * @return 会话详情
     * @throws BusinessException 会话功能未启用或会话不存在 → 404
     */
    public ConversationDetail getDetail(long conversationId) {
        if (!properties.isEnabled()) {
            throw new BusinessException(HttpStatus.NOT_FOUND, "会话功能未启用");
        }
        ConversationRow conversation = repository.findConversation(conversationId)
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND, "会话不存在"));
        List<MessageRow> rows = repository.listMessages(conversationId);
        List<MessageView> messages = new ArrayList<>(rows.size());
        for (MessageRow row : rows) {
            messages.add(toMessageView(row));
        }
        return new ConversationDetail(conversation.id(), trimToNull(conversation.summary()), messages);
    }

    // ---------------------------------------------------------------- 历史拼装

    /**
     * 把摘要与最近消息拼成 historyPrompt：{@code 【历史摘要】…【历史对话】用户：…／助手：…}。
     *
     * @param summary        摘要（可 null）
     * @param recentMessages 最近消息（按 id 升序）
     * @return 历史文本；没有任何内容时返回空串
     */
    static String buildHistoryPrompt(String summary, List<MessageRow> recentMessages) {
        StringBuilder prompt = new StringBuilder();
        if (StringUtils.hasText(summary)) {
            prompt.append("【历史摘要】\n").append(summary.trim()).append("\n\n");
        }
        if (recentMessages != null && !recentMessages.isEmpty()) {
            StringBuilder dialogue = new StringBuilder();
            for (MessageRow message : recentMessages) {
                String content = message.content() == null ? "" : message.content().trim();
                if (content.isEmpty()) {
                    continue;
                }
                String roleLabel = "assistant".equals(message.role()) ? ROLE_ASSISTANT : ROLE_USER;
                dialogue.append(roleLabel).append("：").append(content).append("\n");
            }
            if (dialogue.length() > 0) {
                prompt.append("【历史对话】\n").append(dialogue);
            }
        }
        return prompt.toString().trim();
    }

    /** 拼摘要输入：已有摘要 + 本次要压缩的消息文本。 */
    static String buildSummaryInput(String existingSummary, List<MessageRow> messages) {
        StringBuilder text = new StringBuilder();
        if (StringUtils.hasText(existingSummary)) {
            text.append("【已有摘要】\n").append(existingSummary.trim()).append("\n\n");
        }
        text.append("【新增对话】\n");
        for (MessageRow message : messages) {
            String content = message.content() == null ? "" : message.content().trim();
            String roleLabel = "assistant".equals(message.role()) ? ROLE_ASSISTANT : ROLE_USER;
            text.append(roleLabel).append("：").append(content).append("\n");
        }
        String result = text.toString().trim();
        if (result.length() > MAX_SUMMARY_INPUT_CHARS) {
            result = result.substring(0, MAX_SUMMARY_INPUT_CHARS) + "\n…（内容过长已截断）";
        }
        return result;
    }

    // ---------------------------------------------------------------- 引用/元数据 JSON

    /**
     * 序列化 assistant 消息的 citations 列。
     *
     * <p>无元数据时存纯引用数组（兼容最初的四参 append）；带元数据时存对象
     * {@code {"citations":[...],"refused":..,"cached":..,"rewrittenQuery":..}}，读取时两种格式都兼容。</p>
     */
    private String serializeCitations(List<ChatCitation> citations, Boolean refused, Boolean cached,
                                      String rewrittenQuery) {
        List<ChatCitation> safeCitations = citations == null ? List.of() : citations;
        boolean hasMetadata = refused != null || cached != null || StringUtils.hasText(rewrittenQuery);
        try {
            if (!hasMetadata) {
                return objectMapper.writeValueAsString(safeCitations);
            }
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("citations", safeCitations);
            if (refused != null) {
                envelope.put("refused", refused);
            }
            if (cached != null) {
                envelope.put("cached", cached);
            }
            if (StringUtils.hasText(rewrittenQuery)) {
                envelope.put("rewrittenQuery", rewrittenQuery);
            }
            return objectMapper.writeValueAsString(envelope);
        } catch (Exception e) {
            log.warn("序列化会话引用失败: {}", e.getMessage());
            return "[]";
        }
    }

    /** 解析 citations 列：兼容纯数组（旧格式）与带元数据的对象（新格式）；解析失败降级为空引用。 */
    private ParsedCitations parseCitations(String rawJson) {
        if (!StringUtils.hasText(rawJson)) {
            return new ParsedCitations(List.of(), null, null, null);
        }
        try {
            JsonNode node = objectMapper.readTree(rawJson);
            if (node != null && node.isArray()) {
                return new ParsedCitations(convertCitations(node), null, null, null);
            }
            if (node != null && node.isObject()) {
                List<ChatCitation> citations = node.path("citations").isArray()
                        ? convertCitations(node.path("citations")) : List.of();
                Boolean refused = node.hasNonNull("refused") ? node.get("refused").asBoolean() : null;
                Boolean cached = node.hasNonNull("cached") ? node.get("cached").asBoolean() : null;
                String rewrittenQuery = node.hasNonNull("rewrittenQuery") ? trimToNull(node.get("rewrittenQuery").asText()) : null;
                return new ParsedCitations(citations, refused, cached, rewrittenQuery);
            }
        } catch (Exception e) {
            log.warn("解析会话引用 JSON 失败: {}", e.getMessage());
        }
        return new ParsedCitations(List.of(), null, null, null);
    }

    private List<ChatCitation> convertCitations(JsonNode arrayNode) {
        List<ChatCitation> converted = objectMapper.convertValue(arrayNode, new TypeReference<List<ChatCitation>>() {
        });
        return converted == null ? List.of() : converted;
    }

    /** 把消息行转成前端视图：user 消息无引用/元数据；assistant 消息还原引用与 refused/cached/rewrittenQuery。 */
    private MessageView toMessageView(MessageRow row) {
        String content = row.content() == null ? "" : row.content();
        if ("user".equals(row.role())) {
            return new MessageView(row.role(), content, List.of(), row.createdAt(), null, null, null);
        }
        ParsedCitations parsed = parseCitations(row.citationsJson());
        return new MessageView(row.role(), content, parsed.citations(), row.createdAt(),
                parsed.refused(), parsed.cached(), parsed.rewrittenQuery());
    }

    /** citations 列的解析结果（内部使用）。 */
    private record ParsedCitations(List<ChatCitation> citations,
                                   Boolean refused,
                                   Boolean cached,
                                   String rewrittenQuery) {
    }

    // ---------------------------------------------------------------- 工具方法

    private static long parseConversationId(String conversationId) {
        if (!StringUtils.hasText(conversationId)) {
            return -1L;
        }
        try {
            return Long.parseLong(conversationId.trim());
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static int clampMaxHistoryMessages(int configured) {
        int value = configured > 0 ? configured : 6;
        return Math.max(1, Math.min(MAX_HISTORY_HARD_LIMIT, value));
    }

    private static int clampSummaryThreshold(int configured) {
        int value = configured > 0 ? configured : 8;
        return Math.max(2, Math.min(100, value));
    }

    private static int clampSummaryKeep(int keep, int threshold) {
        int value = keep > 0 ? keep : 4;
        return Math.max(1, Math.min(value, Math.max(1, threshold - 1)));
    }
}
