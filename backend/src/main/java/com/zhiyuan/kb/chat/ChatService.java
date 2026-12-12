package com.zhiyuan.kb.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.common.exception.BusinessException;
import com.zhiyuan.kb.config.ChatProperties;
import com.zhiyuan.kb.rerank.RerankService;
import com.zhiyuan.kb.rerank.RerankedChunk;
import com.zhiyuan.kb.retrieval.RetrievalService;
import com.zhiyuan.kb.retrieval.model.FusedChunk;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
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
 * <p><b>它在整条链路的位置：</b></p>
 * <pre>
 * 用户问题
 *   │ ① retrieve()：RetrievalService 混合召回 + RerankService 精排，得到「引用候选」
 *   │ ② buildCitations()：把候选按顺序编号 [1]..[n]（这个编号就是前端看到的引用编号）
 *   │ ③ shouldRefuse()：相关度太低 → 直接拒答，不调大模型（防幻觉第一道闸）
 *   │ ④ 拼 prompt（资料原文 + 问题）→ 调大模型
 *   │ ⑤ 返回 answer + citations + latencyMs（同步），或 SSE 逐字推送（流式）
 *   ▼
 * 前端：渲染答案里的 [n] → 点击 n 时从 citations[n-1] 找到原文
 * </pre>
 *
 * <p><b>两种调用方式：</b>{@link #ask} 同步返回完整 JSON（Day6 评测脚本用）；
 * {@link #stream} 返回 {@link SseEmitter}，异步推送 meta → token → done 事件（前端聊天页用）。</p>
 *
 * <p><b>拒答策略：</b>Rerank 生效时看 rerank 最高相关度；Rerank 降级时退回看向量余弦相似度，
 * 低于阈值或没有任何候选时直接返回固定拒答文案，不调用大模型，避免模型在没有依据时编造答案。</p>
 */
@Service
@ConditionalOnProperty(prefix = "app.chat", name = "enabled", havingValue = "true", matchIfMissing = true)
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    /** 问题最大长度（超过直接 400，防止超长问题拖垮检索/大模型）。 */
    private static final int MAX_QUESTION_LENGTH = 500;

    /** 引用条数上限（前端选 3/5/8，最多 10 条进 prompt，防止上下文过长）。 */
    private static final int MAX_TOP_K = 10;

    /** SSE 连接最长存活时间：120 秒后自动超时（前端会收到超时并被清理）。 */
    private static final long SSE_TIMEOUT_MILLIS = 120_000L;

    /**
     * 拒答文案（与 DEMO 演示脚本一致，测试和前端都依赖这个固定字符串）。
     * 包级可见：单元测试/集成测试直接引用，避免各处写死中文。
     */
    static final String REFUSAL_ANSWER = "知识库中未找到相关内容。";

    /**
     * 系统提示词：约束模型"只依据资料回答、不编造、用 [n] 标注、资料不足就拒答"。
     * 规则 4 是引用质量迭代时加的：防止模型把"顺带出现关键词"的无关片段也标成引用。
     */
    private static final String SYSTEM_PROMPT = """
            你是「知源知识库」的问答助手，只能依据给定的【资料】回答问题。
            规则：
            1. 只使用【资料】中的信息，不得使用资料之外的知识；
            2. 资料不足以回答时，直接回答「知识库中未找到相关内容」，不要编造；
            3. 引用资料时用 [编号] 标注，编号必须来自【资料】，可以引用多条；
            4. 只标注与结论直接对应的资料编号；资料中仅顺带出现关键词、与问题无关的片段不要引用，不要为凑数而引用；
            5. 用简洁中文回答，先给结论再给依据。
            """;

    /** 混合召回服务（向量 + BM25 + RRF），提供 {@code retrieve(query, topK, candidates)}。 */
    private final RetrievalService retrievalService;

    /** 精排服务：把 RRF 候选压到最终引用条数；不可用时会自动降级为 RRF 顺序。 */
    private final RerankService rerankService;

    /** 大模型客户端：{@link LlmClient#complete} 同步生成，{@link LlmClient#stream} 流式生成。 */
    private final LlmClient llmClient;

    /** 问答配置（app.chat.*）：top-k、min-score、min-vector-score、检索候选数等。 */
    private final ChatProperties chatProperties;

    /**
     * SSE 专用线程池（bean 名 chatExecutor）：把阻塞的"调模型 + 推事件"挪出 Tomcat 工作线程，
     * 避免长连接占满 Web 线程；线程池满时 {@link #stream} 会返回 error 事件而不是拖垮服务。
     */
    private final Executor chatExecutor;

    /** JSON 序列化器：SSE 事件的 data 需要转成 JSON 字符串。 */
    private final ObjectMapper objectMapper;

    /**
     * SseEmitter 工厂：生产环境返回 {@code new SseEmitter(120s)}；
     * 测试可以注入自定义子类（探针），用来断言推送了哪些事件、模拟客户端断开。
     */
    private final Supplier<SseEmitter> emitterFactory;

    /**
     * 生产用构造器：SSE 连接由默认工厂创建；{@link #emitterFactory} 作为测试注入点。
     */
    @Autowired
    public ChatService(RetrievalService retrievalService,
                       RerankService rerankService,
                       LlmClient llmClient,
                       ChatProperties chatProperties,
                       @Qualifier("chatExecutor") Executor chatExecutor,
                       ObjectMapper objectMapper) {
        this(retrievalService, rerankService, llmClient, chatProperties, chatExecutor, objectMapper,
                () -> new SseEmitter(SSE_TIMEOUT_MILLIS));
    }

    /**
     * 测试用构造器：允许注入自定义 SseEmitter（探针），便于验证事件与客户端断开行为。
     * 生产代码走上面的 6 参构造器，长度不影响正常使用。
     */
    ChatService(RetrievalService retrievalService,
                RerankService rerankService,
                LlmClient llmClient,
                ChatProperties chatProperties,
                Executor chatExecutor,
                ObjectMapper objectMapper,
                Supplier<SseEmitter> emitterFactory) {
        this.retrievalService = retrievalService;
        this.rerankService = rerankService;
        this.llmClient = llmClient;
        this.chatProperties = chatProperties;
        this.chatExecutor = chatExecutor;
        this.objectMapper = objectMapper;
        this.emitterFactory = emitterFactory;
    }

    /**
     * 同步问答：一次返回完整回答与引用（Day6 评测脚本、curl 调试都走这个入口）。
     *
     * <p>步骤：校验问题 → 检索+Rerank → 组装引用 → 拒答判断 → 调大模型 → 返回。</p>
     *
     * @param rawQuestion 用户问题（会被 trim，空/超长直接 400）
     * @param topK        引用条数（可选，null 用配置，越界会被夹到 1~10）
     * @return 问答结果（含 refused/answer/citations/latencyMs）
     */
    public ChatResponse ask(String rawQuestion, Integer topK) {
        // ① 记开始时间：nanoTime 是单调时钟，只用来算耗时
        long startedAt = System.nanoTime();
        // ① 校验问题：不能为空/超长
        String question = validateQuestion(rawQuestion);

        // ② 检索 + 精排（耗时单独统计，方便定位瓶颈）
        long retrieveStart = System.nanoTime();
        List<RerankedChunk> reranked = retrieve(question, topK);
        long retrieveMs = elapsedMillis(retrieveStart);

        // ③ 把候选按顺序编号成 [1]..[n]（引用编号在这一步固定，后面不再变）
        List<ChatCitation> citations = buildCitations(reranked);

        // ④ 相关度不够 → 直接拒答，不浪费一次大模型调用
        if (shouldRefuse(reranked)) {
            long latency = elapsedMillis(startedAt);
            log.info("问答拒答 question={} topScore={} citations={} retrieveMs={} latencyMs={}",
                    question, topScore(reranked), citations.size(), retrieveMs, latency);
            return new ChatResponse(question, true, REFUSAL_ANSWER, citations, latency);
        }

        // ⑤ 把引用原文拼进 prompt，让模型基于资料生成答案
        long llmStart = System.nanoTime();
        String answer = llmClient.complete(SYSTEM_PROMPT, buildUserPrompt(question, citations));
        long llmMs = elapsedMillis(llmStart);
        long latency = elapsedMillis(startedAt);

        // ⑥ 模型自己说"没找到"也算拒答：两条拒答路径归一成同一个 refused=true
        boolean refused = isRefusalText(answer);
        log.info("问答完成 question={} refused={} citations={} retrieveMs={} llmMs={} latencyMs={}",
                question, refused, citations.size(), retrieveMs, llmMs, latency);
        return new ChatResponse(question, refused, answer, citations, latency);
    }

    /**
     * 流式问答：返回 SSE 连接，异步推送 meta/token/done 事件（前端聊天页用这个）。
     *
     * <p><b>事件协议：</b></p>
     * <ul>
     *   <li>{@code meta}：{@code {refused, citations[]}} —— 先告诉前端引用列表，可先渲染引用区；</li>
     *   <li>{@code token}：{@code {delta}} —— 增量文本，前端拼接显示"逐字输出"效果；</li>
     *   <li>{@code done}：{@code {answer, refused, citations, latencyMs}} —— 完整答案与收尾信息；</li>
     *   <li>{@code error}：{@code {message}} —— 线程池满/生成失败等异常。</li>
     * </ul>
     *
     * <p>客户端断开后通过 {@code clientGone} 标记尽快停止消费模型流，避免继续计费。</p>
     *
     * @param rawQuestion 用户问题
     * @param topK        引用条数（可选）
     * @return SSE 连接（Controller 直接返回给客户端）
     */
    public SseEmitter stream(String rawQuestion, Integer topK) {
        String question = validateQuestion(rawQuestion);
        SseEmitter emitter = emitterFactory.get();

        // clientGone：客户端断开/超时/异常时置 true，供生成线程快速退出（避免白烧 token）
        AtomicBoolean clientGone = new AtomicBoolean(false);
        emitter.onCompletion(() -> clientGone.set(true));
        emitter.onTimeout(() -> {
            clientGone.set(true);
            emitter.complete();
        });
        emitter.onError(error -> clientGone.set(true));

        try {
            // 真正的检索+生成放到 chatExecutor，Tomcat 线程立即返回、不阻塞
            chatExecutor.execute(() -> doStream(emitter, question, topK, clientGone));
        } catch (RejectedExecutionException e) {
            // 线程池满：不排队、直接拒绝并告诉前端稍后重试（AbortPolicy）
            log.warn("SSE 线程池已满，拒绝问答请求 question={}", question);
            sendQuietly(emitter, "error", Map.of("message", "当前问答请求过多，请稍后重试"));
            emitter.complete();
        }
        return emitter;
    }

    /**
     * SSE 工作线程里的主流程：检索 → meta 事件 → 流式生成 token → done 事件。
     *
     * <p>异常处理：客户端断开时只记日志（不再推事件）；其它异常推 error 事件后关闭连接。</p>
     */
    private void doStream(SseEmitter emitter, String question, Integer topK, AtomicBoolean clientGone) {
        long startedAt = System.nanoTime();
        try {
            // ① 先检索 + 精排（这一步是同步阻塞的，放在 SSE 线程里）
            long retrieveStart = System.nanoTime();
            List<RerankedChunk> reranked = retrieve(question, topK);
            long retrieveMs = elapsedMillis(retrieveStart);
            List<ChatCitation> citations = buildCitations(reranked);
            boolean refused = shouldRefuse(reranked);

            // ② 客户端在检索期间就断开了 → 白检索，直接退出
            if (clientGone.get()) {
                log.info("客户端在检索完成前已断开，跳过生成 question={}", question);
                emitter.complete();
                return;
            }

            // ③ 先发 meta：前端可以先渲染引用区/拒答样式
            sendEvent(emitter, "meta", Map.of("refused", refused, "citations", citations));

            // ④ 拒答只发一个 token 就结束；否则流式生成，每来一段 delta 就推一个 token 事件
            StringBuilder answer = new StringBuilder();
            long llmStart = System.nanoTime();
            if (refused) {
                answer.append(REFUSAL_ANSWER);
                sendQuietly(emitter, "token", Map.of("delta", REFUSAL_ANSWER));
            } else {
                llmClient.stream(SYSTEM_PROMPT, buildUserPrompt(question, citations), delta -> {
                    // 客户端中途断开：抛异常终止流式消费（LLM 客户端会停止读取响应流）
                    if (clientGone.get()) {
                        throw new IllegalStateException("客户端已断开，停止生成");
                    }
                    answer.append(delta);
                    sendQuietly(emitter, "token", Map.of("delta", delta));
                });
            }
            long llmMs = elapsedMillis(llmStart);

            // ⑤ 收尾：完整答案 + 最终拒答标记（模型自己说没找到也算拒答）
            String fullAnswer = answer.toString();
            boolean finalRefused = refused || isRefusalText(fullAnswer);
            long latency = elapsedMillis(startedAt);
            sendEvent(emitter, "done", donePayload(fullAnswer, finalRefused, citations, latency));
            emitter.complete();
            log.info("SSE 问答完成 question={} refused={} citations={} retrieveMs={} llmMs={} latencyMs={}",
                    question, finalRefused, citations.size(), retrieveMs, llmMs, latency);
        } catch (Exception e) {
            // ⑥ 统一收尾：客户端断开只记日志；其它异常推 error 事件
            if (clientGone.get()) {
                log.info("客户端已断开，已中止生成 question={} elapsedMs={}", question, elapsedMillis(startedAt));
            } else {
                log.error("SSE 问答失败 question={}", question, e);
                sendQuietly(emitter, "error", Map.of("message", userMessage(e)));
            }
            emitter.complete();
        }
    }

    /**
     * 检索 + 精排的统一入口：先混合召回（多取候选），再 Rerank 压到 limit 条。
     *
     * @param question 已校验的问题
     * @param topK     期望引用条数（null 走配置，会被夹到 1~10）
     * @return 精排后的引用候选（顺序即引用编号顺序）
     */
    private List<RerankedChunk> retrieve(String question, Integer topK) {
        int limit = clampTopK(topK);
        // 每路召回候选数：配置值夹到 1~100 这个RetrievalCandidates设置了默认20
        int candidates = Math.max(1, Math.min(100, chatProperties.getRetrievalCandidates()));
        // 融合后至少要有 limit 条，但最多 50 条，避免把太多候选送进 Rerank
        int fusedLimit = Math.min(50, Math.max(limit, candidates));
        List<FusedChunk> fused = retrievalService.retrieve(question, fusedLimit, candidates);
        return rerankService.rerank(question, fused, limit);
    }

    /**
     * 把精排结果按顺序编号成引用列表：第 1 条 index=1，第 2 条 index=2……
     *
     * <p>这个 index 就是 prompt 里的 {@code [n]} 编号，也是前端点击引用时的下标依据。</p>
     */
    private static List<ChatCitation> buildCitations(List<RerankedChunk> reranked) {
        int index = 1;
        List<ChatCitation> citations = new ArrayList<>(reranked.size());
        for (RerankedChunk ranked : reranked) {
            FusedChunk chunk = ranked.getChunk();
            citations.add(new ChatCitation(index++, chunk.getChunkId(), chunk.getDocumentId(),
                    chunk.getDocumentName(), chunk.getChunkIndex(), chunk.getHeading(), chunk.getContent()));
        }
        return List.copyOf(citations);
    }

    /**
     * 拼用户 prompt：{@code 【资料】[n] 标题/来源/内容…【问题】}。
     *
     * <p>每条资料都带编号 n，模型被 system prompt 要求只能用这些编号引用；
     * heading 为空时（无标题文档）跳过标题行。</p>
     */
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

    /**
     * 两条拒答路径：Rerank 生效时看 rerank 分数；Rerank 降级时退回看向量余弦相似度。
     * 两种分数的量纲不同（rerank 0~1 相关性、余弦 -1~1 相似度），不能混用同一个阈值。
     */
    private boolean shouldRefuse(List<RerankedChunk> reranked) {
        if (reranked.isEmpty()) {
            return true; // 一条候选都没有，必须拒答
        }
        RerankedChunk top = reranked.get(0);
        if (top.isRerankApplied()) {
            return top.getScore() < chatProperties.getMinScore(); // 精排分低于阈值
        }
        Double vectorScore = top.getChunk().getVectorScore();
        return vectorScore == null || vectorScore < chatProperties.getMinVectorScore(); // 降级兜底
    }

    /** 取当前排名第一的分数（用于日志；没有候选时记 0）。 */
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

    /**
     * 计算本次问答最终引用条数：null 用配置 top-k，再夹到 [1, 10]。
     * （前端可以传 3/5/8，但传 99 也只会取 10。）
     */
    private int clampTopK(Integer topK) {
        // 查看配置类是否设置了默认是 没有的话硬编码5
        int configured = chatProperties.getTopK() > 0 ? chatProperties.getTopK() : 5;
        int actual = topK == null ? configured : topK;
        return Math.max(1, Math.min(MAX_TOP_K, actual));
    }

    /**
     * 验证问题是否为空或过长，返回 trim 后的问题。
     *
     * @throws BusinessException 空问题/超长问题 → 400
     */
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

    /**
     * 发送一个带 JSON data 的 SSE 事件；抛 IOException 让调用方感知客户端断开。
     */
    private void sendEvent(SseEmitter emitter, String eventName, Object data) throws IOException {
        emitter.send(SseEmitter.event()
                .name(eventName)
                .data(objectMapper.writeValueAsString(data), MediaType.APPLICATION_JSON));
    }

    /**
     * 尽力发送事件：客户端已断开（IOException / emitter 已关闭）时只记 debug 日志，不影响主流程。
     */
    private void sendQuietly(SseEmitter emitter, String eventName, Object data) {
        try {
            sendEvent(emitter, eventName, data);
        } catch (IOException | IllegalStateException e) {
            log.debug("SSE 推送失败（客户端可能已断开）：{}", e.getMessage());
        }
    }

    /** 组装 done 事件的 payload（用 LinkedHashMap 保证 JSON 字段顺序稳定，便于调试）。 */
    private static Map<String, Object> donePayload(String answer, boolean refused,
                                                   List<ChatCitation> citations, long latencyMs) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("answer", answer);
        payload.put("refused", refused);
        payload.put("citations", citations);
        payload.put("latencyMs", latencyMs);
        return payload;
    }

    /** 从 nanoTime 起点计算毫秒耗时（nanoTime 只能相减，不能当时间戳用）。 */
    private static long elapsedMillis(long startedAtNanos) {
        return (System.nanoTime() - startedAtNanos) / 1_000_000;
    }

    /** SSE 失败时的用户可读消息：异常 message 为空白时兜底成通用文案。 */
    private static String userMessage(Exception e) {
        return e.getMessage() == null || e.getMessage().isBlank() ? "问答服务暂时不可用" : e.getMessage();
    }
}
