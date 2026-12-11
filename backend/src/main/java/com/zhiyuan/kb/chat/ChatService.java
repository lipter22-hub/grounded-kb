package com.zhiyuan.kb.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.common.exception.BusinessException;
import com.zhiyuan.kb.config.ChatProperties;
import com.zhiyuan.kb.rerank.RerankService;
import com.zhiyuan.kb.rerank.RerankedChunk;
import com.zhiyuan.kb.retrieval.RetrievalService;
import com.zhiyuan.kb.retrieval.model.FusedChunk;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * RAG 问答服务：召回 → Rerank → 引用组装 → 大模型生成（支持同步与 SSE 流式）。
 *
 * <p>拒答策略：Rerank 最高相关度低于阈值、或没有任何候选时，不调用大模型，直接返回固定拒答文案，
 * 避免模型在没有依据时编造答案。</p>
 */
@Service
@ConditionalOnProperty(prefix = "app.chat", name = "enabled", havingValue = "true", matchIfMissing = true)
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    /** 问题最大长度。 */
    private static final int MAX_QUESTION_LENGTH = 500;

    /** 引用条数上限。 */
    private static final int MAX_TOP_K = 10;

    /** SSE 连接最长存活时间。 */
    private static final long SSE_TIMEOUT_MILLIS = 120_000L;

    /** 拒答文案（与 DEMO 演示脚本一致）。 */
    static final String REFUSAL_ANSWER = "知识库中未找到相关内容。";

    private static final String SYSTEM_PROMPT = """
            你是「知源知识库」的问答助手，只能依据给定的【资料】回答问题。
            规则：
            1. 只使用【资料】中的信息，不得使用资料之外的知识；
            2. 资料不足以回答时，直接回答「知识库中未找到相关内容」，不要编造；
            3. 引用资料时用 [编号] 标注，编号必须来自【资料】，可以引用多条；
            4. 只标注与结论直接对应的资料编号；资料中仅顺带出现关键词、与问题无关的片段不要引用，不要为凑数而引用；
            5. 用简洁中文回答，先给结论再给依据。
            """;

    private final RetrievalService retrievalService;
    private final RerankService rerankService;
    private final LlmClient llmClient;
    private final ChatProperties chatProperties;
    private final Executor chatExecutor;
    private final ObjectMapper objectMapper;

    public ChatService(RetrievalService retrievalService,
                       RerankService rerankService,
                       LlmClient llmClient,
                       ChatProperties chatProperties,
                       @Qualifier("chatExecutor") Executor chatExecutor,
                       ObjectMapper objectMapper) {
        this.retrievalService = retrievalService;
        this.rerankService = rerankService;
        this.llmClient = llmClient;
        this.chatProperties = chatProperties;
        this.chatExecutor = chatExecutor;
        this.objectMapper = objectMapper;
    }

    /**
     * 同步问答：一次返回完整回答与引用。
     *
     * @param rawQuestion 用户问题
     * @param topK        引用条数（可选）
     * @return 问答结果
     */
    public ChatResponse ask(String rawQuestion, Integer topK) {
        long startedAt = System.nanoTime();
        String question = validateQuestion(rawQuestion);
        List<RerankedChunk> reranked = retrieve(question, topK);
        List<ChatCitation> citations = buildCitations(reranked);
        if (shouldRefuse(reranked)) {
            log.info("问答拒答 question={} topScore={}", question, topScore(reranked));
            return new ChatResponse(question, true, REFUSAL_ANSWER, citations, elapsedMillis(startedAt));
        }
        String answer = llmClient.complete(SYSTEM_PROMPT, buildUserPrompt(question, citations));
        long latency = elapsedMillis(startedAt);
        boolean refused = isRefusalText(answer);
        log.info("问答完成 question={} refused={} citations={} latencyMs={}",
                question, refused, citations.size(), latency);
        return new ChatResponse(question, refused, answer, citations, latency);
    }

    /**
     * 流式问答：返回 SSE 连接，异步推送 meta/token/done 事件。
     *
     * <p>事件协议：meta（拒答标记 + 引用列表）→ token（增量文本，多条）→ done（完整答案与耗时）；
     * 失败时推送 error 事件。</p>
     *
     * @param rawQuestion 用户问题
     * @param topK        引用条数（可选）
     * @return SSE 连接
     */
    public SseEmitter stream(String rawQuestion, Integer topK) {
        String question = validateQuestion(rawQuestion);
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MILLIS);
        emitter.onTimeout(emitter::complete);
        emitter.onError(error -> log.debug("SSE 连接异常：{}", error.getMessage()));
        chatExecutor.execute(() -> doStream(emitter, question, topK));
        return emitter;
    }

    private void doStream(SseEmitter emitter, String question, Integer topK) {
        long startedAt = System.nanoTime();
        try {
            List<RerankedChunk> reranked = retrieve(question, topK);
            List<ChatCitation> citations = buildCitations(reranked);
            boolean refused = shouldRefuse(reranked);
            sendEvent(emitter, "meta", Map.of("refused", refused, "citations", citations));

            StringBuilder answer = new StringBuilder();
            if (refused) {
                answer.append(REFUSAL_ANSWER);
                sendEvent(emitter, "token", Map.of("delta", REFUSAL_ANSWER));
            } else {
                llmClient.stream(SYSTEM_PROMPT, buildUserPrompt(question, citations), delta -> {
                    answer.append(delta);
                    sendQuietly(emitter, "token", Map.of("delta", delta));
                });
            }
            String fullAnswer = answer.toString();
            boolean finalRefused = refused || isRefusalText(fullAnswer);
            long latency = elapsedMillis(startedAt);
            sendEvent(emitter, "done", donePayload(fullAnswer, finalRefused, citations, latency));
            emitter.complete();
            log.info("SSE 问答完成 question={} refused={} citations={} latencyMs={}",
                    question, finalRefused, citations.size(), latency);
        } catch (Exception e) {
            log.error("SSE 问答失败 question={}", question, e);
            sendQuietly(emitter, "error", Map.of("message", userMessage(e)));
            emitter.complete();
        }
    }

    private List<RerankedChunk> retrieve(String question, Integer topK) {
        int limit = clampTopK(topK);
        int candidates = Math.max(1, Math.min(100, chatProperties.getRetrievalCandidates()));
        int fusedLimit = Math.min(50, Math.max(limit, candidates));
        List<FusedChunk> fused = retrievalService.retrieve(question, fusedLimit, candidates);
        return rerankService.rerank(question, fused, limit);
    }

    private static List<ChatCitation> buildCitations(List<RerankedChunk> reranked) {
        int index = 1;
        List<ChatCitation> citations = new java.util.ArrayList<>(reranked.size());
        for (RerankedChunk ranked : reranked) {
            FusedChunk chunk = ranked.getChunk();
            citations.add(new ChatCitation(index++, chunk.getChunkId(), chunk.getDocumentId(),
                    chunk.getDocumentName(), chunk.getChunkIndex(), chunk.getHeading(), chunk.getContent()));
        }
        return List.copyOf(citations);
    }

    private static String buildUserPrompt(String question, List<ChatCitation> citations) {
        StringBuilder prompt = new StringBuilder("【资料】\n");
        for (ChatCitation citation : citations) {
            prompt.append('[').append(citation.index()).append("] ");
            if (StringUtils.hasText(citation.heading())) {
                prompt.append("标题：").append(citation.heading()).append('\n');
            }
            prompt.append("来源：").append(citation.documentName())
                    .append("（切块 ").append(citation.chunkIndex()).append("）\n")
                    .append("内容：").append(citation.content()).append("\n\n");
        }
        prompt.append("【问题】\n").append(question);
        return prompt.toString();
    }

    private boolean shouldRefuse(List<RerankedChunk> reranked) {
        if (reranked.isEmpty()) {
            return true;
        }
        RerankedChunk top = reranked.get(0);
        return top.isRerankApplied() && top.getScore() < chatProperties.getMinScore();
    }

    private static double topScore(List<RerankedChunk> reranked) {
        return reranked.isEmpty() ? 0.0 : reranked.get(0).getScore();
    }

    /**
     * 大模型自身判断资料不足时会输出固定拒答文案；这种情况也要把 refused 标记为 true，
     * 使前端/评测看到统一的拒答状态（阈值拒答与模型拒答两条路径归一）。
     */
    private static boolean isRefusalText(String answer) {
        return answer != null && answer.contains(REFUSAL_ANSWER);
    }

    private int clampTopK(Integer topK) {
        int configured = chatProperties.getTopK() > 0 ? chatProperties.getTopK() : 5;
        int actual = topK == null ? configured : topK;
        return Math.max(1, Math.min(MAX_TOP_K, actual));
    }

    private static String validateQuestion(String rawQuestion) {
        String question = rawQuestion == null ? "" : rawQuestion.trim();
        if (question.isEmpty()) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "问题不能为空");
        }
        if (question.length() > MAX_QUESTION_LENGTH) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "问题过长（最多 " + MAX_QUESTION_LENGTH + " 字）");
        }
        return question;
    }

    private void sendEvent(SseEmitter emitter, String eventName, Object data) throws IOException {
        emitter.send(SseEmitter.event()
                .name(eventName)
                .data(objectMapper.writeValueAsString(data), MediaType.APPLICATION_JSON));
    }

    private void sendQuietly(SseEmitter emitter, String eventName, Object data) {
        try {
            sendEvent(emitter, eventName, data);
        } catch (IOException | IllegalStateException e) {
            log.debug("SSE 推送失败（客户端可能已断开）：{}", e.getMessage());
        }
    }

    private static Map<String, Object> donePayload(String answer, boolean refused,
                                                   List<ChatCitation> citations, long latencyMs) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("answer", answer);
        payload.put("refused", refused);
        payload.put("citations", citations);
        payload.put("latencyMs", latencyMs);
        return payload;
    }

    private static long elapsedMillis(long startedAtNanos) {
        return (System.nanoTime() - startedAtNanos) / 1_000_000;
    }

    private static String userMessage(Exception e) {
        return e.getMessage() == null || e.getMessage().isBlank() ? "问答服务暂时不可用" : e.getMessage();
    }
}
