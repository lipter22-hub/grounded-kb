package com.zhiyuan.kb.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.cache.AnswerCache;
import com.zhiyuan.kb.cache.CachedAnswer;
import com.zhiyuan.kb.config.ChatProperties;
import com.zhiyuan.kb.conversation.ConversationHistory;
import com.zhiyuan.kb.conversation.ConversationService;
import com.zhiyuan.kb.metrics.QaMetrics;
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
 *   │ ⓪（新增）多轮会话：会话功能开启时创建/加载会话并拼出历史 historyPrompt（未带 id 则新建会话）
 *   │ ⓪（新增）缓存：按「原问题 + historyPrompt + topK」查 AnswerCache，命中直接回放（不检索、不调大模型）
 *   │ ①（新增）Query Rewrite：有历史且开启改写时，把追问改写成独立可检索问题 effectiveQuestion
 *   │ ② retrieve()：RetrievalService 混合召回 + RerankService 精排（用 effectiveQuestion）
 *   │ ③ buildCitations()：把候选按顺序编号 [1]..[n]（这个编号就是前端看到的引用编号）
 *   │ ④ shouldRefuse()：相关度太低 → 直接拒答，不调大模型（防幻觉第一道闸）
 *   │ ⑤ 拼 prompt（资料原文 + 历史对话 + 问题）→ 调大模型
 *   │ ⑥（新增）写回缓存（拒答也缓存）、追加会话消息、按需生成摘要
 *   ▼
 * 前端：渲染答案里的 [n] → 点击 n 时从 citations[n-1] 找到原文
 * </pre>
 *
 * <p><b>两种调用方式：</b>{@link #ask} 同步返回完整 JSON（Day6 评测脚本用）；
 * {@link #stream} 返回 {@link SseEmitter}，异步推送 meta → token → done 事件（前端聊天页用）。</p>
 *
 * <p><b>会话创建策略（重要）：</b>{@code app.conversation.enabled=true}（默认）时，每次问答都会落到
 * 一个会话上：请求未带 {@code conversationId}（null/空白）、或带的是非法/不存在的 id 时，
 * 由 {@link ConversationService#getOrCreate(String)} 创建一个新会话并在响应（同步 JSON 与 SSE 的
 * meta/done）里返回真实 {@code conversationId}；前端首次提问因此自动拿到会话 id、后续追问自动带上，
 * 多轮历史/问题改写/缓存键随之生效。只有 {@code app.conversation.enabled=false} 时才退化为单轮问答
 * （不创建会话、不加载/追加历史、不做问题改写），Day6 评测脚本通过该开关保持无会话副作用。</p>
 *
 * <p><b>拒答策略：</b>Rerank 生效时看 rerank 最高相关度；Rerank 降级时退回看向量余弦相似度，
 * 低于阈值或没有任何候选时直接返回固定拒答文案，不调用大模型，避免模型在没有依据时编造答案。</p>
 */
@Service
@ConditionalOnProperty(prefix = "app.chat", name = "enabled", havingValue = "true", matchIfMissing = true)
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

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

    /**
     * 问题改写（Query Rewrite）系统提示词：结合历史把追问改写成独立可检索的问题。
     * 强调"只输出改写后的一个问题"，避免模型把解释/答案混进改写结果。
     */
    static final String REWRITE_SYSTEM_PROMPT = """
            你是知识库检索的问题改写助手。用户正在多轮对话中追问，请结合【历史对话】，把【当前问题】改写成一个不依赖上下文、可独立检索的完整问题。
            要求：
            1. 把代词（如“它”“这个”“该功能”“上述”）替换为历史对话中明确的对象，补全省略的主语/限定条件；
            2. 保留当前问题的核心意图，不要改变原意，不要回答当前问题；
            3. 不要编造历史对话中没有的信息；
            4. 只输出改写后的一个问题本身，不要输出解释、前后缀、引号、编号或多个问题。
            """;

    /** 改写结果常见的多余前缀（模型偶尔不听话时兜底清理）。 */
    private static final List<String> REWRITE_PREFIXES = List.of(
            "改写后的问题：", "改写后的问题:", "改写后问题：", "改写后问题:",
            "改写：", "改写:", "改写后：", "改写后:",
            "问题：", "问题:", "独立问题：", "独立问题:");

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

    /** 多轮会话服务：创建/加载会话、拼历史、追加消息、按需摘要（仅带 conversationId 时使用）。 */
    private final ConversationService conversationService;

    /** 问答缓存：键 = 用户原问题 + historyPrompt + topK；默认配置下是 NoOp 实现。 */
    private final AnswerCache answerCache;

    /** 监控指标：问答计数/耗时、缓存命中率。 */
    private final QaMetrics qaMetrics;

    /**
     * SseEmitter 工厂：生产环境返回 {@code new SseEmitter(120s)}；
     * 测试可以注入自定义子类（探针），用来断言推送了哪些事件、模拟客户端断开。
     */
    private final Supplier<SseEmitter> emitterFactory;

    /**
     * 生产用构造器：Spring 注入全部依赖，SSE 连接由默认工厂创建。
     */
    @Autowired
    public ChatService(RetrievalService retrievalService,
                       RerankService rerankService,
                       LlmClient llmClient,
                       ChatProperties chatProperties,
                       @Qualifier("chatExecutor") Executor chatExecutor,
                       ObjectMapper objectMapper,
                       ConversationService conversationService,
                       AnswerCache answerCache,
                       QaMetrics qaMetrics) {
        this(retrievalService, rerankService, llmClient, chatProperties, chatExecutor, objectMapper,
                conversationService, answerCache, qaMetrics, () -> new SseEmitter(SSE_TIMEOUT_MILLIS));
    }

    /**
     * 测试用构造器（包级可见）：额外允许注入自定义 SseEmitter（探针），便于验证事件与客户端断开行为。
     * 生产代码走上面的 9 参构造器。
     */
    ChatService(RetrievalService retrievalService,
                RerankService rerankService,
                LlmClient llmClient,
                ChatProperties chatProperties,
                Executor chatExecutor,
                ObjectMapper objectMapper,
                ConversationService conversationService,
                AnswerCache answerCache,
                QaMetrics qaMetrics,
                Supplier<SseEmitter> emitterFactory) {
        this.retrievalService = retrievalService;
        this.rerankService = rerankService;
        this.llmClient = llmClient;
        this.chatProperties = chatProperties;
        this.chatExecutor = chatExecutor;
        this.objectMapper = objectMapper;
        this.conversationService = conversationService;
        this.answerCache = answerCache;
        this.qaMetrics = qaMetrics;
        this.emitterFactory = emitterFactory == null ? () -> new SseEmitter(SSE_TIMEOUT_MILLIS) : emitterFactory;
    }

    // ================================================================ 同步问答

    /**
     * 同步问答（单轮）：等价于 {@code ask(rawQuestion, topK, null)}。
     *
     * @param rawQuestion 用户问题（会被 trim，空/超长直接 400）
     * @param topK        引用条数（可选，null 用配置，越界会被夹到 1~10）
     * @return 问答结果
     */
    public ChatResponse ask(String rawQuestion, Integer topK) {
        return ask(rawQuestion, topK, null);
    }

    /**
     * 同步问答：一次返回完整回答与引用（Day6 评测脚本、curl 调试、前端非流式兜底都走这个入口）。
     *
     * <p>步骤：校验问题 →（会话开启时）创建/加载会话与历史 → 查缓存（命中直接回放）→
     * 问题改写 → 检索+Rerank → 组装引用 → 拒答判断 → 调大模型 → 写缓存/追加会话 → 返回。</p>
     *
     * @param rawQuestion    用户问题（会被 trim，空/超长直接 400）
     * @param topK           引用条数（可选，null 用配置，越界会被夹到 1~10）
     * @param conversationId 会话 id（可选；会话开启时为空/非法会新建会话并在结果中返回真实 id；
     *                       仅会话功能关闭时为空才表示单轮问答）
     * @return 问答结果（含 refused/answer/citations/latencyMs/conversationId/rewrittenQuery/cached）
     */
    public ChatResponse ask(String rawQuestion, Integer topK, String conversationId) {
        long startedAt = System.nanoTime();
        String question = QuestionValidator.validate(rawQuestion);
        int limit = clampTopK(topK);

        // ⓪ 多轮会话：会话开启时创建/加载会话与历史（未带或非法 id 都会新建会话并返回真实 id）
        ConversationScope scope = prepareConversation(question, conversationId);
        String historyPrompt = scope.historyPrompt();

        // ⓪ 缓存查询：检索之前；键 = 用户原问题 + historyPrompt + topK
        CachedAnswer cachedAnswer = lookupCache(question, historyPrompt, limit);
        if (cachedAnswer != null) {
            qaMetrics.recordCache(true);
            boolean refused = cachedAnswer.refused();
            String answer = cachedAnswer.answer() == null ? "" : cachedAnswer.answer();
            List<ChatCitation> citations = cachedAnswer.citations() == null ? List.of() : cachedAnswer.citations();
            // 命中缓存也照常记会话（cached=true）并按需摘要
            appendConversation(scope, question, answer, citations, refused, true, null);
            long latency = elapsedMillis(startedAt);
            qaMetrics.recordChat("sync", refused, true, latency);
            log.info("问答命中缓存 question={} conversationId={} refused={} citations={} latencyMs={}",
                    question, scope.conversationId(), refused, citations.size(), latency);
            return new ChatResponse(question, refused, answer, citations, latency,
                    conversationIdString(scope), null, true);
        }
        qaMetrics.recordCache(false);

        // ① Query Rewrite：有历史 + 开启改写时，把追问改写成独立可检索的问题（失败回退原问题）
        String rewrittenQuery = null;
        String effectiveQuestion = question;
        if (scope.conversationId() != null && StringUtils.hasText(historyPrompt)
                && conversationService.isRewriteEnabled()) {
            rewrittenQuery = rewriteQuestion(question, historyPrompt);
            if (StringUtils.hasText(rewrittenQuery)) {
                effectiveQuestion = rewrittenQuery;
            }
        }

        // ② 检索 + 精排（耗时单独统计，方便定位瓶颈）
        long retrieveStart = System.nanoTime();
        List<RerankedChunk> reranked = retrieve(effectiveQuestion, topK);
        long retrieveMs = elapsedMillis(retrieveStart);

        // ③ 把候选按顺序编号成 [1]..[n]（引用编号在这一步固定，后面不再变）
        List<ChatCitation> citations = buildCitations(reranked);

        // ④ 相关度不够 → 直接拒答，不浪费一次大模型调用；否则 ⑤ 调模型
        boolean refused;
        String answer;
        long llmMs = 0L;
        if (shouldRefuse(reranked)) {
            refused = true;
            answer = REFUSAL_ANSWER;
        } else {
            long llmStart = System.nanoTime();
            answer = llmClient.complete(SYSTEM_PROMPT, buildUserPrompt(effectiveQuestion, citations, historyPrompt));
            if (answer == null) {
                answer = "";
            }
            llmMs = elapsedMillis(llmStart);
            // ⑥ 模型自己说"没找到"也算拒答：两条拒答路径归一成同一个 refused=true
            refused = isRefusalText(answer);
        }

        // ⑦ 写缓存（拒答也缓存）+ 会话落库/摘要
        storeCache(question, historyPrompt, limit, new CachedAnswer(refused, answer, citations));
        appendConversation(scope, question, answer, citations, refused, false, rewrittenQuery);

        long latency = elapsedMillis(startedAt);
        qaMetrics.recordChat("sync", refused, false, latency);
        log.info("问答完成 question={} rewrittenQuery={} conversationId={} refused={} citations={} retrieveMs={} llmMs={} latencyMs={}",
                question, rewrittenQuery, scope.conversationId(), refused, citations.size(), retrieveMs, llmMs, latency);
        return new ChatResponse(question, refused, answer, citations, latency,
                conversationIdString(scope), rewrittenQuery, false);
    }

    // ================================================================ 流式问答（SSE）

    /**
     * 流式问答（单轮）：等价于 {@code stream(rawQuestion, topK, null)}。
     */
    public SseEmitter stream(String rawQuestion, Integer topK) {
        return stream(rawQuestion, topK, null);
    }

    /**
     * 流式问答：返回 SSE 连接，异步推送 meta/token/done 事件（前端聊天页用这个）。
     *
     * <p><b>事件协议：</b></p>
     * <ul>
     *   <li>{@code meta}：{@code {refused, citations[], conversationId, rewrittenQuery, cached}}
     *       —— 先告诉前端引用列表与拒答标记，可先渲染引用区；</li>
     *   <li>{@code token}：{@code {delta}} —— 增量文本，前端拼接显示"逐字输出"效果；</li>
     *   <li>{@code done}：{@code {answer, refused, citations, latencyMs, conversationId, rewrittenQuery, cached}}
     *       —— 完整答案与收尾信息；</li>
     *   <li>{@code error}：{@code {message}} —— 线程池满/生成失败等异常。</li>
     * </ul>
     *
     * <p>缓存命中时：meta → 整段答案作为单个 token 事件 → done，且不检索、不调大模型。
     * 客户端断开后通过 {@code clientGone} 标记尽快停止消费模型流，避免继续计费。</p>
     *
     * @param rawQuestion    用户问题
     * @param topK           引用条数（可选）
     * @param conversationId 会话 id（可选；会话开启时为空/非法会新建会话并在 meta/done 返回真实 id）
     * @return SSE 连接（Controller 直接返回给客户端）
     */
    public SseEmitter stream(String rawQuestion, Integer topK, String conversationId) {
        String question = QuestionValidator.validate(rawQuestion);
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
            chatExecutor.execute(() -> doStream(emitter, question, topK, conversationId, clientGone));
        } catch (RejectedExecutionException e) {
            // 线程池满：不排队、直接拒绝并告诉前端稍后重试（AbortPolicy）
            log.warn("SSE 线程池已满，拒绝问答请求 question={}", question);
            sendQuietly(emitter, "error", Map.of("message", "当前问答请求过多，请稍后重试"));
            emitter.complete();
        }
        return emitter;
    }

    /**
     * SSE 工作线程里的主流程：（会话）→ 缓存 → 改写 → 检索 → meta → 流式生成 token → done → 写缓存/会话。
     *
     * <p>异常处理：客户端断开时只记日志（不再推事件）；其它异常推 error 事件后关闭连接。</p>
     */
    private void doStream(SseEmitter emitter, String question, Integer topK, String conversationId,
                          AtomicBoolean clientGone) {
        long startedAt = System.nanoTime();
        try {
            int limit = clampTopK(topK);

            // ⓪ 多轮会话（会话开启时：未带/非法 id 会新建会话并返回真实 id）
            ConversationScope scope = prepareConversation(question, conversationId);
            String historyPrompt = scope.historyPrompt();

            // ⓪ 缓存：命中时 meta → 整段答案（单 token）→ done，不检索、不调大模型
            CachedAnswer cachedAnswer = lookupCache(question, historyPrompt, limit);
            if (cachedAnswer != null) {
                qaMetrics.recordCache(true);
                boolean refused = cachedAnswer.refused();
                String answer = cachedAnswer.answer() == null ? "" : cachedAnswer.answer();
                List<ChatCitation> citations = cachedAnswer.citations() == null ? List.of() : cachedAnswer.citations();
                if (clientGone.get()) {
                    log.info("客户端在缓存回放前已断开，跳过响应 question={}", question);
                    emitter.complete();
                    return;
                }
                sendEvent(emitter, "meta", metaPayload(refused, citations, scope.conversationId(), null, true));
                sendQuietly(emitter, "token", Map.of("delta", answer));
                long latency = elapsedMillis(startedAt);
                sendEvent(emitter, "done", donePayload(answer, refused, citations, latency,
                        scope.conversationId(), null, true));
                emitter.complete();
                qaMetrics.recordChat("stream", refused, true, latency);
                log.info("SSE 问答命中缓存 question={} conversationId={} refused={} citations={} latencyMs={}",
                        question, scope.conversationId(), refused, citations.size(), latency);
                // 收尾放到 done 之后：写会话（含可能的摘要大模型调用）不拖慢客户端收尾
                appendConversation(scope, question, answer, citations, refused, true, null);
                return;
            }
            qaMetrics.recordCache(false);

            // ① Query Rewrite（有历史 + 开启改写）
            String rewrittenQuery = null;
            String effectiveQuestion = question;
            if (scope.conversationId() != null && StringUtils.hasText(historyPrompt)
                    && conversationService.isRewriteEnabled()) {
                rewrittenQuery = rewriteQuestion(question, historyPrompt);
                if (StringUtils.hasText(rewrittenQuery)) {
                    effectiveQuestion = rewrittenQuery;
                }
            }

            // ② 先检索 + 精排（这一步是同步阻塞的，放在 SSE 线程里）
            long retrieveStart = System.nanoTime();
            List<RerankedChunk> reranked = retrieve(effectiveQuestion, topK);
            long retrieveMs = elapsedMillis(retrieveStart);
            List<ChatCitation> citations = buildCitations(reranked);
            boolean refused = shouldRefuse(reranked);

            // 客户端在检索期间就断开了 → 白检索，直接退出
            if (clientGone.get()) {
                log.info("客户端在检索完成前已断开，跳过生成 question={}", question);
                emitter.complete();
                return;
            }

            // ③ 先发 meta：前端可以先渲染引用区/拒答样式
            sendEvent(emitter, "meta", metaPayload(refused, citations, scope.conversationId(), rewrittenQuery, false));

            // ④ 拒答只发一个 token 就结束；否则流式生成，每来一段 delta 就推一个 token 事件
            StringBuilder answer = new StringBuilder();
            long llmStart = System.nanoTime();
            if (refused) {
                answer.append(REFUSAL_ANSWER);
                sendQuietly(emitter, "token", Map.of("delta", REFUSAL_ANSWER));
            } else {
                llmClient.stream(SYSTEM_PROMPT,
                        buildUserPrompt(effectiveQuestion, citations, historyPrompt), delta -> {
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
            sendEvent(emitter, "done", donePayload(fullAnswer, finalRefused, citations, latency,
                    scope.conversationId(), rewrittenQuery, false));
            emitter.complete();
            qaMetrics.recordChat("stream", finalRefused, false, latency);
            log.info("SSE 问答完成 question={} rewrittenQuery={} conversationId={} refused={} citations={} retrieveMs={} llmMs={} latencyMs={}",
                    question, rewrittenQuery, scope.conversationId(), finalRefused, citations.size(), retrieveMs, llmMs, latency);
            // 收尾放到 done 之后：写缓存与会话（含可能的摘要大模型调用）不拖慢客户端收尾
            storeCache(question, historyPrompt, limit, new CachedAnswer(finalRefused, fullAnswer, citations));
            appendConversation(scope, question, fullAnswer, citations, finalRefused, false, rewrittenQuery);
        } catch (Exception e) {
            // 统一收尾：客户端断开只记日志；其它异常推 error 事件
            if (clientGone.get()) {
                log.info("客户端已断开，已中止生成 question={} elapsedMs={}", question, elapsedMillis(startedAt));
            } else {
                log.error("SSE 问答失败 question={}", question, e);
                sendQuietly(emitter, "error", Map.of("message", userMessage(e)));
            }
            emitter.complete();
        }
    }

    // ================================================================ 会话 / 改写 / 缓存

    /**
     * 准备会话上下文。
     *
     * <p><b>策略：</b>{@code app.conversation.enabled=true} 时总是落到一个会话：请求带非空且存在/合法的
     * conversationId 则复用，未带（null/空白）或非法/不存在则由 ConversationService 新建并返回真实 id；
     * 只有会话功能关闭（或未注入 ConversationService）时才返回空上下文（conversationId=null、
     * historyPrompt=""），即单轮问答：不创建会话、不 append、不做改写。</p>
     *
     * <p>创建/加载失败（数据库异常等）时降级为单轮问答继续回答，不阻断主流程。</p>
     */
    private ConversationScope prepareConversation(String question, String conversationId) {
        if (conversationService == null || !conversationService.isEnabled()) {
            return new ConversationScope(null, "");
        }
        String trimmedConversationId = conversationId == null ? null : conversationId.trim();
        Long id;
        try {
            // 缺失/空白/非法/不存在的 conversationId 统一交给 getOrCreate：新建会话并返回真实 BIGSERIAL id
            id = conversationService.getOrCreate(trimmedConversationId);
        } catch (Exception e) {
            log.warn("加载/创建会话失败，降级为单轮问答 conversationId={}: {}", trimmedConversationId, e.getMessage());
            return new ConversationScope(null, "");
        }
        if (id == null) {
            return new ConversationScope(null, "");
        }
        String historyPrompt = "";
        try {
            ConversationHistory history = conversationService.loadHistory(id);
            if (history != null && history.historyPrompt() != null) {
                historyPrompt = history.historyPrompt().trim();
            }
        } catch (Exception e) {
            log.warn("加载会话历史失败，按无历史继续 conversationId={}: {}", id, e.getMessage());
        }
        return new ConversationScope(id, historyPrompt);
    }

    /**
     * 问题改写：结合历史把当前追问改写成独立可检索的问题。
     *
     * @return 改写后的问题；模型失败/返回空/与原问题相同（清理前缀引号后）时返回 null，调用方回退原问题
     */
    private String rewriteQuestion(String question, String historyPrompt) {
        try {
            String raw = llmClient.complete(REWRITE_SYSTEM_PROMPT, buildRewriteUserPrompt(question, historyPrompt));
            String cleaned = cleanRewrittenQuestion(raw, question);
            if (StringUtils.hasText(cleaned) && !cleaned.equals(question)) {
                log.debug("问题改写 question={} → rewrittenQuery={}", question, cleaned);
                return cleaned;
            }
        } catch (Exception e) {
            log.warn("问题改写失败，回退原问题 question={}: {}", question, e.getMessage());
        }
        return null;
    }

    /** 改写请求的用户提示：历史对话 + 当前问题（明确要求只输出改写后的问题）。 */
    static String buildRewriteUserPrompt(String question, String historyPrompt) {
        return "【历史对话】\n" + (historyPrompt == null ? "" : historyPrompt.trim())
                + "\n\n【当前问题】\n" + question
                + "\n\n请只输出改写后的独立问题：";
    }

    /**
     * 清洗改写结果：去掉首尾空白、只取第一行有效内容、去掉常见前缀与包裹引号、超长截断。
     *
     * @return 清洗后的问题；为空则返回 null（调用方回退原问题）
     */
    static String cleanRewrittenQuestion(String raw, String originalQuestion) {
        if (raw == null) {
            return null;
        }
        String firstLine = "";
        for (String line : raw.trim().split("\\R")) {
            String candidate = line.trim();
            if (!candidate.isEmpty()) {
                firstLine = candidate;
                break;
            }
        }
        String text = firstLine;
        if (text.isEmpty()) {
            return null;
        }
        for (String prefix : REWRITE_PREFIXES) {
            if (text.startsWith(prefix)) {
                text = text.substring(prefix.length()).trim();
                break;
            }
        }
        text = stripWrappingQuotes(text).trim();
        if (text.isEmpty()) {
            return null;
        }
        if (text.length() > QuestionValidator.MAX_QUESTION_LENGTH) {
            text = text.substring(0, QuestionValidator.MAX_QUESTION_LENGTH);
        }
        return text.isEmpty() ? null : text;
    }

    /** 去掉成对包裹引号："…" / “…” / '…' / 「…」 / 『…』。 */
    private static String stripWrappingQuotes(String text) {
        if (text.length() < 2) {
            return text;
        }
        char first = text.charAt(0);
        char last = text.charAt(text.length() - 1);
        boolean wrapped = (first == '"' && last == '"')
                || (first == '“' && last == '”')
                || (first == '\'' && last == '\'')
                || (first == '「' && last == '」')
                || (first == '『' && last == '』');
        return wrapped ? text.substring(1, text.length() - 1) : text;
    }

    /** 查询缓存（异常按未命中处理，缓存不可用不能影响问答）。 */
    private CachedAnswer lookupCache(String question, String historyPrompt, int topK) {
        if (answerCache == null) {
            return null;
        }
        try {
            return answerCache.get(question, historyPrompt, topK);
        } catch (Exception e) {
            log.warn("读取问答缓存失败，按未命中处理: {}", e.getMessage());
            return null;
        }
    }

    /** 写入缓存（拒答也缓存；失败只记日志，不影响问答结果）。 */
    private void storeCache(String question, String historyPrompt, int topK, CachedAnswer answer) {
        if (answerCache == null) {
            return;
        }
        try {
            answerCache.put(question, historyPrompt, topK, answer);
        } catch (Exception e) {
            log.warn("写入问答缓存失败（忽略）: {}", e.getMessage());
        }
    }

    /**
     * 追加会话消息并按需生成摘要。只在会话存在（会话功能开启，scope.conversationId != null）时执行；
     * ConversationService 内部已吞掉异常，这里再兜一层，保证绝不影响问答主流程。
     */
    private void appendConversation(ConversationScope scope, String question, String answer,
                                    List<ChatCitation> citations, boolean refused, boolean cached,
                                    String rewrittenQuery) {
        if (scope == null || scope.conversationId() == null || conversationService == null) {
            return;
        }
        try {
            conversationService.append(scope.conversationId(), question, answer, citations,
                    refused, cached, rewrittenQuery);
            conversationService.maybeSummarize(scope.conversationId());
        } catch (Exception e) {
            log.warn("记录会话消息失败（不影响问答主流程）conversationId={}: {}",
                    scope.conversationId(), e.getMessage());
        }
    }

    // ================================================================ 检索 / 引用 / 拒答

    /**
     * 检索 + 精排的统一入口：先混合召回（多取候选），再 Rerank 压到 limit 条。
     *
     * @param question 已校验（必要时已改写）的问题
     * @param topK     期望引用条数（null 走配置，会被夹到 1~10）
     * @return 精排后的引用候选（顺序即引用编号顺序）
     */
    private List<RerankedChunk> retrieve(String question, Integer topK) {
        int limit = clampTopK(topK);
        // 每路召回候选数：配置值夹到 1~100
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
        int configured = chatProperties.getTopK() > 0 ? chatProperties.getTopK() : 5;
        int actual = topK == null ? configured : topK;
        return Math.max(1, Math.min(MAX_TOP_K, actual));
    }

    // ================================================================ 提示词 / 载荷 / SSE 工具

    /**
     * 拼用户 prompt：{@code 【资料】[n] 标题/来源/内容…【历史对话】…【问题】}。
     *
     * <p>每条资料都带编号 n，模型被 system prompt 要求只能用这些编号引用；
     * heading 为空时（无标题文档）跳过标题行；historyPrompt 为空（单轮问答）时跳过历史段。</p>
     */
    static String buildUserPrompt(String question, List<ChatCitation> citations, String historyPrompt) {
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
        if (StringUtils.hasText(historyPrompt)) {
            prompt.append("【历史对话】\n").append(historyPrompt.trim()).append("\n\n");
        }
        prompt.append("【问题】\n").append(question);
        return prompt.toString();
    }

    /** SSE meta 载荷：拒答标记 + 引用 + 会话/改写/缓存信息（字段名与前端 api.js 对齐）。 */
    private static Map<String, Object> metaPayload(boolean refused, List<ChatCitation> citations,
                                                   Long conversationId, String rewrittenQuery, boolean cached) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("refused", refused);
        payload.put("citations", citations);
        payload.put("conversationId", conversationId == null ? null : String.valueOf(conversationId));
        payload.put("rewrittenQuery", rewrittenQuery);
        payload.put("cached", cached);
        return payload;
    }

    /** 组装 done 事件的 payload（用 LinkedHashMap 保证 JSON 字段顺序稳定，便于调试）。 */
    private static Map<String, Object> donePayload(String answer, boolean refused,
                                                   List<ChatCitation> citations, long latencyMs,
                                                   Long conversationId, String rewrittenQuery, boolean cached) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("answer", answer);
        payload.put("refused", refused);
        payload.put("citations", citations);
        payload.put("latencyMs", latencyMs);
        payload.put("conversationId", conversationId == null ? null : String.valueOf(conversationId));
        payload.put("rewrittenQuery", rewrittenQuery);
        payload.put("cached", cached);
        return payload;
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

    /** 从 nanoTime 起点计算毫秒耗时（nanoTime 只能相减，不能当时间戳用）。 */
    private static long elapsedMillis(long startedAtNanos) {
        return (System.nanoTime() - startedAtNanos) / 1_000_000;
    }

    /** SSE 失败时的用户可读消息：异常 message 为空白时兜底成通用文案。 */
    private static String userMessage(Exception e) {
        return e.getMessage() == null || e.getMessage().isBlank() ? "问答服务暂时不可用" : e.getMessage();
    }

    private static String conversationIdString(ConversationScope scope) {
        return scope == null || scope.conversationId() == null ? null : String.valueOf(scope.conversationId());
    }

    /** 一次问答的会话上下文：conversationId 为 null 表示单轮问答。 */
    private record ConversationScope(Long conversationId, String historyPrompt) {
    }
}
