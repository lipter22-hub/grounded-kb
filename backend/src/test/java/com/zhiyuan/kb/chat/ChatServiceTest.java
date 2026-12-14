package com.zhiyuan.kb.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.cache.AnswerCache;
import com.zhiyuan.kb.cache.CachedAnswer;
import com.zhiyuan.kb.common.exception.BusinessException;
import com.zhiyuan.kb.config.ChatProperties;
import com.zhiyuan.kb.conversation.ConversationHistory;
import com.zhiyuan.kb.conversation.ConversationService;
import com.zhiyuan.kb.metrics.QaMetrics;
import com.zhiyuan.kb.rerank.RerankService;
import com.zhiyuan.kb.rerank.RerankedChunk;
import com.zhiyuan.kb.retrieval.RetrievalService;
import com.zhiyuan.kb.retrieval.model.FusedChunk;
import com.zhiyuan.kb.retrieval.model.RetrievedChunk;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter.DataWithMediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * ChatService 单元测试：验证引用组装、拒答策略、prompt 拼装与参数校验；
 * 以及 P1a 新增的多轮会话、Query Rewrite、问答缓存（命中/拒答缓存）与指标记录，不访问数据库与外部服务。
 */
class ChatServiceTest {

    private static final String HISTORY = "用户：什么是 Recall@k？\n助手：Recall@k 衡量前 k 条结果是否召回相关文档。";

    private RetrievalService retrievalService;
    private RerankService rerankService;
    private LlmClient llmClient;
    private ConversationService conversationService;
    private FakeAnswerCache answerCache;
    private QaMetrics qaMetrics;
    private ChatService chatService;

    @BeforeEach
    void setUp() {
        retrievalService = mock(RetrievalService.class);
        rerankService = mock(RerankService.class);
        llmClient = mock(LlmClient.class);
        conversationService = mock(ConversationService.class);
        answerCache = new FakeAnswerCache();
        qaMetrics = mock(QaMetrics.class);
        chatService = new ChatService(retrievalService, rerankService, llmClient,
                defaultProperties(), Runnable::run, new ObjectMapper(),
                conversationService, answerCache, qaMetrics);
    }

    // ================================================================ 单轮问答（原有行为）

    @Test
    void ask_returnsAnswerWithCitationsAndGroundedPrompt() {
        FusedChunk first = fused(1L, "知识库.md", "Recall@5 衡量是否召回");
        FusedChunk second = fused(2L, "部署.md", "部署需要设置环境变量");
        when(retrievalService.retrieve(anyString(), anyInt(), anyInt())).thenReturn(List.of(first, second));
        when(rerankService.rerank(anyString(), anyList(), anyInt())).thenReturn(List.of(
                new RerankedChunk(first, 0.9, 1, true),
                new RerankedChunk(second, 0.4, 2, true)));
        when(llmClient.complete(anyString(), anyString())).thenReturn("Recall@5 衡量是否召回[1]。");

        ChatResponse response = chatService.ask("Recall@k 怎么算？", 2);

        assertThat(response.refused()).isFalse();
        assertThat(response.question()).isEqualTo("Recall@k 怎么算？");
        assertThat(response.answer()).isEqualTo("Recall@5 衡量是否召回[1]。");
        assertThat(response.citations()).hasSize(2);
        assertThat(response.citations().get(0).index()).isEqualTo(1);
        assertThat(response.citations().get(0).chunkId()).isEqualTo(1L);
        assertThat(response.citations().get(0).documentName()).isEqualTo("知识库.md");
        assertThat(response.citations().get(1).index()).isEqualTo(2);
        // 会话功能关闭（单轮）：不创建/加载/追加会话，也没有 conversationId/rewrittenQuery，cached=false
        assertThat(response.conversationId()).isNull();
        assertThat(response.rewrittenQuery()).isNull();
        assertThat(response.cached()).isFalse();
        // 只查询过会话开关，未创建/加载/追加会话
        verify(conversationService).isEnabled();
        verifyNoMoreInteractions(conversationService);
        ArgumentCaptor<String> userPrompt = ArgumentCaptor.forClass(String.class);
        verify(llmClient).complete(anyString(), userPrompt.capture());
        assertThat(userPrompt.getValue())
                .contains("【资料】", "[1]", "[2]", "Recall@k 怎么算？", "知识库.md")
                .doesNotContain("【历史对话】");
        verify(qaMetrics).recordCache(false);
        verify(qaMetrics).recordChat(eq("sync"), eq(false), eq(false), anyLong());
    }

    @Test
    void ask_lowRerankScore_refusesWithoutCallingLlm() {
        FusedChunk chunk = fused(1L, "文档.md", "无关内容");
        when(retrievalService.retrieve(anyString(), anyInt(), anyInt())).thenReturn(List.of(chunk));
        when(rerankService.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankedChunk(chunk, 0.05, 1, true)));

        ChatResponse response = chatService.ask("今天天气怎么样", null);

        assertThat(response.refused()).isTrue();
        assertThat(response.answer()).isEqualTo(ChatService.REFUSAL_ANSWER);
        assertThat(response.citations()).hasSize(1);
        assertThat(response.cached()).isFalse();
        verifyNoInteractions(llmClient);
        verify(qaMetrics).recordChat(eq("sync"), eq(true), eq(false), anyLong());
    }

    @Test
    void ask_llmSaysNotFound_marksRefused() {
        FusedChunk chunk = fused(1L, "文档.md", "无关内容");
        when(retrievalService.retrieve(anyString(), anyInt(), anyInt())).thenReturn(List.of(chunk));
        when(rerankService.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankedChunk(chunk, 0.9, 1, true)));
        when(llmClient.complete(anyString(), anyString())).thenReturn(ChatService.REFUSAL_ANSWER);

        ChatResponse response = chatService.ask("今天天气怎么样", null);

        assertThat(response.refused()).isTrue();
        assertThat(response.answer()).isEqualTo(ChatService.REFUSAL_ANSWER);
        assertThat(response.citations()).hasSize(1);
        verify(llmClient).complete(anyString(), anyString());
    }

    @Test
    void ask_noCandidates_refuses() {
        when(retrievalService.retrieve(anyString(), anyInt(), anyInt())).thenReturn(List.of());
        when(rerankService.rerank(anyString(), anyList(), anyInt())).thenReturn(List.of());

        ChatResponse response = chatService.ask("不存在的问题", null);

        assertThat(response.refused()).isTrue();
        assertThat(response.citations()).isEmpty();
        verifyNoInteractions(llmClient);
    }

    @Test
    void ask_blankQuestion_throws400() {
        BusinessException exception = catchThrowableOfType(
                () -> chatService.ask("   ", null), BusinessException.class);

        assertThat(exception).isNotNull();
        assertThat(exception.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void ask_tooLongQuestion_throws400() {
        BusinessException exception = catchThrowableOfType(
                () -> chatService.ask("x".repeat(501), null), BusinessException.class);

        assertThat(exception).isNotNull();
        assertThat(exception.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void ask_topK_isClampedToTen() {
        FusedChunk chunk = fused(1L, "A.md", "内容");
        when(retrievalService.retrieve(anyString(), anyInt(), anyInt())).thenReturn(List.of(chunk));
        when(rerankService.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankedChunk(chunk, 0.9, 1, true)));
        when(llmClient.complete(anyString(), anyString())).thenReturn("答案[1]");

        chatService.ask("问题", 99);

        verify(rerankService).rerank(anyString(), anyList(), eq(10));
    }

    @Test
    void ask_rerankDisabled_lowVectorScore_refusesWithoutCallingLlm() {
        FusedChunk chunk = fusedWithVector(1L, "文档.md", "无关内容", 0.15);
        when(retrievalService.retrieve(anyString(), anyInt(), anyInt())).thenReturn(List.of(chunk));
        when(rerankService.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankedChunk(chunk, 0.02, 1, false)));

        ChatResponse response = chatService.ask("今天天气怎么样", null);

        assertThat(response.refused()).isTrue();
        assertThat(response.answer()).isEqualTo(ChatService.REFUSAL_ANSWER);
        verifyNoInteractions(llmClient);
    }

    @Test
    void ask_rerankDisabled_highVectorScore_callsLlm() {
        FusedChunk chunk = fusedWithVector(1L, "文档.md", "召回相关内容", 0.75);
        when(retrievalService.retrieve(anyString(), anyInt(), anyInt())).thenReturn(List.of(chunk));
        when(rerankService.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankedChunk(chunk, 0.02, 1, false)));
        when(llmClient.complete(anyString(), anyString())).thenReturn("答案[1]");

        ChatResponse response = chatService.ask("召回怎么算", null);

        assertThat(response.refused()).isFalse();
        verify(llmClient).complete(anyString(), anyString());
    }

    // ================================================================ 多轮会话

    @Test
    void ask_withConversationId_injectsHistoryPromptAndAppendsMessages() {
        enableConversation("1", 100L, HISTORY);
        FusedChunk chunk = fused(1L, "知识库.md", "Recall@5 衡量是否召回");
        when(retrievalService.retrieve(anyString(), anyInt(), anyInt())).thenReturn(List.of(chunk));
        when(rerankService.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankedChunk(chunk, 0.9, 1, true)));
        when(llmClient.complete(anyString(), anyString())).thenReturn("它衡量前 5 条是否召回相关文档[1]。");

        ChatResponse response = chatService.ask("它怎么算？", 2, "1");

        assertThat(response.refused()).isFalse();
        assertThat(response.conversationId()).isEqualTo("100");
        assertThat(response.rewrittenQuery()).isNull();
        assertThat(response.cached()).isFalse();
        // 未开启改写：检索仍用原问题，但回答 prompt 带上了历史
        verify(retrievalService).retrieve(eq("它怎么算？"), anyInt(), anyInt());
        ArgumentCaptor<String> userPrompt = ArgumentCaptor.forClass(String.class);
        verify(llmClient).complete(anyString(), userPrompt.capture());
        assertThat(userPrompt.getValue())
                .contains("【历史对话】")
                .contains("用户：什么是 Recall@k？")
                .contains("【问题】\n它怎么算？");
        // 会话落库：user + assistant 两条 + 按需摘要；无改写时 rewrittenQuery=null
        verify(conversationService).append(eq(100L), eq("它怎么算？"),
                eq("它衡量前 5 条是否召回相关文档[1]。"), anyList(), eq(false), eq(false), isNull());
        verify(conversationService).maybeSummarize(100L);
    }

    @Test
    void ask_withInvalidConversationId_createsNewConversationAndReturnsRealId() {
        enableConversation("not-a-number", 555L, "");
        FusedChunk chunk = fused(1L, "知识库.md", "内容");
        when(retrievalService.retrieve(anyString(), anyInt(), anyInt())).thenReturn(List.of(chunk));
        when(rerankService.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankedChunk(chunk, 0.9, 1, true)));
        when(llmClient.complete(anyString(), anyString())).thenReturn("答案[1]");

        ChatResponse response = chatService.ask("问题", null, "not-a-number");

        assertThat(response.conversationId()).isEqualTo("555");
        assertThat(response.rewrittenQuery()).isNull();
        verify(conversationService).append(eq(555L), eq("问题"), eq("答案[1]"), anyList(),
                eq(false), eq(false), isNull());
    }

    @Test
    void ask_withoutConversationId_isSingleTurnWithoutConversationSideEffects() {
        when(conversationService.isEnabled()).thenReturn(false);
        FusedChunk chunk = fused(1L, "知识库.md", "内容");
        when(retrievalService.retrieve(anyString(), anyInt(), anyInt())).thenReturn(List.of(chunk));
        when(rerankService.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankedChunk(chunk, 0.9, 1, true)));
        when(llmClient.complete(anyString(), anyString())).thenReturn("答案[1]");

        ChatResponse response = chatService.ask("单轮问题", null);

        assertThat(response.conversationId()).isNull();
        assertThat(response.rewrittenQuery()).isNull();
        verify(conversationService).isEnabled();
        verifyNoMoreInteractions(conversationService);
    }

    @Test
    void ask_withoutConversationId_whenEnabled_createsConversationAndReturnsRealId() {
        // 会话开启时：请求未带 conversationId → getOrCreate(null) 新建会话，响应返回真实 id 并落库消息
        enableConversation(null, 777L, "");
        FusedChunk chunk = fused(1L, "知识库.md", "内容");
        when(retrievalService.retrieve(anyString(), anyInt(), anyInt())).thenReturn(List.of(chunk));
        when(rerankService.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankedChunk(chunk, 0.9, 1, true)));
        when(llmClient.complete(anyString(), anyString())).thenReturn("答案[1]");

        ChatResponse response = chatService.ask("第一问", null);

        assertThat(response.conversationId()).isEqualTo("777");
        assertThat(response.rewrittenQuery()).isNull();
        assertThat(response.cached()).isFalse();
        verify(conversationService).getOrCreate(isNull());
        verify(conversationService).append(eq(777L), eq("第一问"), eq("答案[1]"), anyList(),
                eq(false), eq(false), isNull());
        verify(conversationService).maybeSummarize(777L);
        // 无历史 → 不做改写，回答 prompt 不出现历史段
        ArgumentCaptor<String> userPrompt = ArgumentCaptor.forClass(String.class);
        verify(llmClient).complete(anyString(), userPrompt.capture());
        assertThat(userPrompt.getValue()).doesNotContain("【历史对话】");
    }

    @Test
    void stream_withoutConversationId_whenEnabled_createsConversationAndReportsId() {
        RecordingSseEmitter recorder = new RecordingSseEmitter();
        ChatService service = new ChatService(retrievalService, rerankService, llmClient,
                defaultProperties(), Runnable::run, new ObjectMapper(),
                conversationService, answerCache, qaMetrics, () -> recorder);
        enableConversation(null, 888L, "");
        FusedChunk chunk = fused(1L, "知识库.md", "内容");
        when(retrievalService.retrieve(anyString(), anyInt(), anyInt())).thenReturn(List.of(chunk));
        when(rerankService.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankedChunk(chunk, 0.9, 1, true)));
        doAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            Consumer<String> onDelta = invocation.getArgument(2);
            onDelta.accept("答案[1]");
            return null;
        }).when(llmClient).stream(anyString(), anyString(), any());

        service.stream("第一问", null);

        assertThat(recorder.payloads.get(0))
                .contains("\"conversationId\":\"888\"")
                .contains("\"cached\":false");
        assertThat(recorder.payloads.get(2))
                .contains("\"conversationId\":\"888\"")
                .contains("\"answer\":\"答案[1]\"");
        verify(conversationService).getOrCreate(isNull());
        verify(conversationService).append(eq(888L), eq("第一问"), eq("答案[1]"), anyList(),
                eq(false), eq(false), isNull());
        verify(conversationService).maybeSummarize(888L);
    }

    // ================================================================ Query Rewrite

    @Test
    void ask_withHistoryAndRewriteEnabled_rewritesQuestionForRetrievalAndPrompt() {
        enableConversation("1", 100L, HISTORY);
        when(conversationService.isRewriteEnabled()).thenReturn(true);
        stubLlm("Recall@k 的计算方式是什么？", "Recall@k 衡量前 k 条是否召回[1]。");
        FusedChunk chunk = fused(1L, "知识库.md", "Recall@5 衡量是否召回");
        when(retrievalService.retrieve(anyString(), anyInt(), anyInt())).thenReturn(List.of(chunk));
        when(rerankService.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankedChunk(chunk, 0.9, 1, true)));

        ChatResponse response = chatService.ask("它怎么算？", 2, "1");

        assertThat(response.rewrittenQuery()).isEqualTo("Recall@k 的计算方式是什么？");
        assertThat(response.answer()).isEqualTo("Recall@k 衡量前 k 条是否召回[1]。");
        // 检索与回答 prompt 都用改写后的独立问题
        verify(retrievalService).retrieve(eq("Recall@k 的计算方式是什么？"), anyInt(), anyInt());
        ArgumentCaptor<String> userPrompt = ArgumentCaptor.forClass(String.class);
        verify(llmClient, org.mockito.Mockito.times(2)).complete(anyString(), userPrompt.capture());
        // 第 1 次是改写请求（带历史 + 当前问题），第 2 次是回答请求（带历史 + 改写后问题）
        assertThat(userPrompt.getAllValues().get(0))
                .contains("【历史对话】", "【当前问题】\n它怎么算？");
        assertThat(userPrompt.getAllValues().get(1))
                .contains("【历史对话】", "【问题】\nRecall@k 的计算方式是什么？");
        // 会话记录保留用户原问题，并带上 rewrittenQuery
        verify(conversationService).append(eq(100L), eq("它怎么算？"), eq("Recall@k 衡量前 k 条是否召回[1]。"),
                anyList(), eq(false), eq(false), eq("Recall@k 的计算方式是什么？"));
    }

    @Test
    void ask_rewritePromptLeakage_isCleanedToSingleQuestion() {
        enableConversation("1", 100L, HISTORY);
        when(conversationService.isRewriteEnabled()).thenReturn(true);
        stubLlm("改写后的问题：“Recall@k 的计算方式是什么？”\n补充说明：不应出现", "答案[1]");
        FusedChunk chunk = fused(1L, "知识库.md", "内容");
        when(retrievalService.retrieve(anyString(), anyInt(), anyInt())).thenReturn(List.of(chunk));
        when(rerankService.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankedChunk(chunk, 0.9, 1, true)));

        ChatResponse response = chatService.ask("它怎么算？", null, "1");

        assertThat(response.rewrittenQuery()).isEqualTo("Recall@k 的计算方式是什么？");
        verify(retrievalService).retrieve(eq("Recall@k 的计算方式是什么？"), anyInt(), anyInt());
    }

    @Test
    void ask_rewriteFails_fallsBackToOriginalQuestion() {
        enableConversation("1", 100L, HISTORY);
        when(conversationService.isRewriteEnabled()).thenReturn(true);
        when(llmClient.complete(anyString(), anyString())).thenAnswer(invocation -> {
            String system = invocation.getArgument(0);
            if (ChatService.REWRITE_SYSTEM_PROMPT.equals(system)) {
                throw new IllegalStateException("改写服务不可用");
            }
            return "答案[1]";
        });
        FusedChunk chunk = fused(1L, "知识库.md", "内容");
        when(retrievalService.retrieve(anyString(), anyInt(), anyInt())).thenReturn(List.of(chunk));
        when(rerankService.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankedChunk(chunk, 0.9, 1, true)));

        ChatResponse response = chatService.ask("它怎么算？", null, "1");

        assertThat(response.rewrittenQuery()).isNull();
        assertThat(response.refused()).isFalse();
        verify(retrievalService).retrieve(eq("它怎么算？"), anyInt(), anyInt());
    }

    @Test
    void ask_rewriteReturnsSameQuestion_keepsNullRewrittenQuery() {
        enableConversation("1", 100L, HISTORY);
        when(conversationService.isRewriteEnabled()).thenReturn(true);
        stubLlm("它怎么算？", "答案[1]");
        FusedChunk chunk = fused(1L, "知识库.md", "内容");
        when(retrievalService.retrieve(anyString(), anyInt(), anyInt())).thenReturn(List.of(chunk));
        when(rerankService.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankedChunk(chunk, 0.9, 1, true)));

        ChatResponse response = chatService.ask("它怎么算？", null, "1");

        assertThat(response.rewrittenQuery()).isNull();
        verify(retrievalService).retrieve(eq("它怎么算？"), anyInt(), anyInt());
    }

    // ================================================================ 问答缓存

    @Test
    void ask_cacheHit_replaysWithoutRetrievalOrLlmAndStillAppendsConversation() {
        enableConversation("1", 100L, HISTORY);
        List<ChatCitation> citations = List.of(
                new ChatCitation(1, 11L, 21L, "知识库.md", 0, "标题", "Recall@5 衡量是否召回"));
        answerCache.preload("它怎么算？", HISTORY, 2,
                new CachedAnswer(false, "缓存答案[1]。", citations));

        ChatResponse response = chatService.ask("它怎么算？", 2, "1");

        assertThat(response.cached()).isTrue();
        assertThat(response.refused()).isFalse();
        assertThat(response.answer()).isEqualTo("缓存答案[1]。");
        assertThat(response.citations()).isEqualTo(citations);
        assertThat(response.conversationId()).isEqualTo("100");
        assertThat(response.rewrittenQuery()).isNull();
        verifyNoInteractions(retrievalService, rerankService, llmClient);
        verify(qaMetrics).recordCache(true);
        verify(qaMetrics).recordChat(eq("sync"), eq(false), eq(true), anyLong());
        // 命中缓存也照常记会话（cached=true）并触发摘要
        verify(conversationService).append(eq(100L), eq("它怎么算？"), eq("缓存答案[1]。"),
                eq(citations), eq(false), eq(true), isNull());
        verify(conversationService).maybeSummarize(100L);
    }

    @Test
    void ask_singleTurn_cacheHit_doesNotTouchConversation() {
        when(conversationService.isEnabled()).thenReturn(false);
        List<ChatCitation> citations = List.of(new ChatCitation(1, 11L, 21L, "A.md", 0, "", "内容"));
        answerCache.preload("单轮问题", "", 5, new CachedAnswer(false, "缓存答案[1]", citations));

        ChatResponse response = chatService.ask("单轮问题", null);

        assertThat(response.cached()).isTrue();
        assertThat(response.conversationId()).isNull();
        verifyNoInteractions(retrievalService, llmClient);
        verify(conversationService).isEnabled();
        verifyNoMoreInteractions(conversationService);
        verify(qaMetrics).recordChat(eq("sync"), eq(false), eq(true), anyLong());
    }

    @Test
    void ask_refusalIsCached_andSecondAskHitsCacheWithoutLlm() {
        FusedChunk chunk = fused(1L, "文档.md", "无关内容");
        when(retrievalService.retrieve(anyString(), anyInt(), anyInt())).thenReturn(List.of(chunk));
        when(rerankService.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankedChunk(chunk, 0.05, 1, true)));

        ChatResponse first = chatService.ask("今天天气怎么样", null);
        ChatResponse second = chatService.ask("今天天气怎么样", null);

        assertThat(first.refused()).isTrue();
        assertThat(first.cached()).isFalse();
        assertThat(second.refused()).isTrue();
        assertThat(second.cached()).isTrue();
        assertThat(second.answer()).isEqualTo(ChatService.REFUSAL_ANSWER);
        assertThat(second.citations()).hasSize(1);
        // 拒答路径两次都不调用大模型；第二次命中缓存后连检索都不做
        verifyNoInteractions(llmClient);
        verify(retrievalService, org.mockito.Mockito.times(1)).retrieve(anyString(), anyInt(), anyInt());
        verify(qaMetrics).recordCache(false);
        verify(qaMetrics).recordCache(true);
        verify(qaMetrics).recordChat(eq("sync"), eq(true), eq(false), anyLong());
        verify(qaMetrics).recordChat(eq("sync"), eq(true), eq(true), anyLong());
        assertThat(answerCache.puts).hasSize(1);
    }

    @Test
    void ask_cacheKeyIncludesHistoryPrompt() {
        enableConversation("1", 100L, HISTORY);
        FusedChunk chunk = fused(1L, "知识库.md", "内容");
        when(retrievalService.retrieve(anyString(), anyInt(), anyInt())).thenReturn(List.of(chunk));
        when(rerankService.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankedChunk(chunk, 0.9, 1, true)));
        when(llmClient.complete(anyString(), anyString())).thenReturn("答案[1]");

        chatService.ask("它怎么算？", 2, "1");

        assertThat(answerCache.gets).containsExactly("它怎么算？|" + HISTORY + "|2");
        assertThat(answerCache.puts).containsExactly("它怎么算？|" + HISTORY + "|2");
    }

    @Test
    void ask_differentHistoryDoesNotHitCache() {
        enableConversation("1", 100L, HISTORY);
        answerCache.preload("它怎么算？", "另一段历史", 5,
                new CachedAnswer(false, "不该命中的缓存答案", List.of()));
        FusedChunk chunk = fused(1L, "知识库.md", "内容");
        when(retrievalService.retrieve(anyString(), anyInt(), anyInt())).thenReturn(List.of(chunk));
        when(rerankService.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankedChunk(chunk, 0.9, 1, true)));
        when(llmClient.complete(anyString(), anyString())).thenReturn("新答案[1]");

        ChatResponse response = chatService.ask("它怎么算？", null, "1");

        assertThat(response.cached()).isFalse();
        assertThat(response.answer()).isEqualTo("新答案[1]");
        verify(retrievalService).retrieve(anyString(), anyInt(), anyInt());
    }

    // ================================================================ SSE 边界场景

    @Test
    void stream_threadPoolRejected_emitsErrorEventAndCompletes() {
        RecordingSseEmitter recorder = new RecordingSseEmitter();
        ChatService service = new ChatService(retrievalService, rerankService, llmClient,
                defaultProperties(), command -> {
                    throw new java.util.concurrent.RejectedExecutionException("pool full");
                }, new ObjectMapper(), conversationService, answerCache, qaMetrics, () -> recorder);

        SseEmitter emitter = service.stream("问题", null);

        assertThat(emitter).isSameAs(recorder);
        assertThat(recorder.eventNames).containsExactly("error");
        assertThat(recorder.payloads.get(0)).contains("当前问答请求过多");
        assertThat(recorder.completed.get()).isTrue();
        verifyNoInteractions(retrievalService, llmClient);
    }

    @Test
    void stream_clientDisconnected_stopsConsumingLlmStream() {
        RecordingSseEmitter recorder = new RecordingSseEmitter();
        ChatService service = new ChatService(retrievalService, rerankService, llmClient,
                defaultProperties(), Runnable::run, new ObjectMapper(),
                conversationService, answerCache, qaMetrics, () -> recorder);
        FusedChunk chunk = fused(1L, "文档.md", "召回相关内容");
        when(retrievalService.retrieve(anyString(), anyInt(), anyInt())).thenReturn(List.of(chunk));
        when(rerankService.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankedChunk(chunk, 0.9, 1, true)));
        AtomicBoolean generationStopped = new AtomicBoolean(false);
        doAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            Consumer<String> onDelta = invocation.getArgument(2);
            onDelta.accept("甲");
            recorder.fireError(new IOException("Broken pipe"));
            try {
                onDelta.accept("乙");
            } catch (IllegalStateException expected) {
                generationStopped.set(true);
                throw expected;
            }
            return null;
        }).when(llmClient).stream(anyString(), anyString(), any());

        SseEmitter emitter = service.stream("召回怎么算", null);

        assertThat(emitter).isSameAs(recorder);
        assertThat(generationStopped.get()).as("客户端断开后应停止消费模型流").isTrue();
        assertThat(recorder.eventNames).containsExactly("meta", "token");
        assertThat(recorder.payloads.get(1)).contains("甲").doesNotContain("乙");
        assertThat(recorder.completed.get()).isTrue();
        // 客户端断开属于不完整回答：不写缓存
        assertThat(answerCache.puts).isEmpty();
    }

    @Test
    void stream_singleTurn_emitsMetaTokenDoneWithNewFieldsAndRecordsMetrics() {
        RecordingSseEmitter recorder = new RecordingSseEmitter();
        ChatService service = new ChatService(retrievalService, rerankService, llmClient,
                defaultProperties(), Runnable::run, new ObjectMapper(),
                conversationService, answerCache, qaMetrics, () -> recorder);
        FusedChunk chunk = fused(1L, "知识库.md", "Recall@5 衡量是否召回");
        when(retrievalService.retrieve(anyString(), anyInt(), anyInt())).thenReturn(List.of(chunk));
        when(rerankService.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankedChunk(chunk, 0.9, 1, true)));
        doAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            Consumer<String> onDelta = invocation.getArgument(2);
            onDelta.accept("Recall@5 ");
            onDelta.accept("衡量是否召回[1]。");
            return null;
        }).when(llmClient).stream(anyString(), anyString(), any());

        service.stream("Recall@k 怎么算？", 2);

        assertThat(recorder.eventNames).containsExactly("meta", "token", "token", "done");
        String meta = recorder.payloads.get(0);
        assertThat(meta)
                .contains("\"refused\":false")
                .contains("\"conversationId\":null")
                .contains("\"rewrittenQuery\":null")
                .contains("\"cached\":false")
                .contains("知识库.md");
        String done = recorder.payloads.get(3);
        assertThat(done)
                .contains("\"answer\":\"Recall@5 衡量是否召回[1]。\"")
                .contains("\"refused\":false")
                .contains("\"latencyMs\":")
                .contains("\"conversationId\":null")
                .contains("\"rewrittenQuery\":null")
                .contains("\"cached\":false");
        verify(qaMetrics).recordCache(false);
        verify(qaMetrics).recordChat(eq("stream"), eq(false), eq(false), anyLong());
        // 未命中缓存 → 正常写缓存
        assertThat(answerCache.puts).containsExactly("Recall@k 怎么算？||2");
    }

    @Test
    void stream_cacheHit_emitsSingleTokenAndSkipsRetrievalAndLlm() {
        RecordingSseEmitter recorder = new RecordingSseEmitter();
        ChatService service = new ChatService(retrievalService, rerankService, llmClient,
                defaultProperties(), Runnable::run, new ObjectMapper(),
                conversationService, answerCache, qaMetrics, () -> recorder);
        enableConversation("1", 100L, "");
        List<ChatCitation> citations = List.of(
                new ChatCitation(1, 11L, 21L, "知识库.md", 0, "标题", "缓存片段"));
        answerCache.preload("它怎么算？", "", 3, new CachedAnswer(false, "缓存答案[1]。", citations));

        service.stream("它怎么算？", 3, "1");

        assertThat(recorder.eventNames).containsExactly("meta", "token", "done");
        String meta = recorder.payloads.get(0);
        assertThat(meta)
                .contains("\"refused\":false")
                .contains("\"conversationId\":\"100\"")
                .contains("\"rewrittenQuery\":null")
                .contains("\"cached\":true");
        assertThat(recorder.payloads.get(1)).contains("缓存答案[1]。");
        String done = recorder.payloads.get(2);
        assertThat(done)
                .contains("\"answer\":\"缓存答案[1]。\"")
                .contains("\"conversationId\":\"100\"")
                .contains("\"cached\":true");
        verifyNoInteractions(retrievalService, rerankService, llmClient);
        verify(qaMetrics).recordCache(true);
        verify(qaMetrics).recordChat(eq("stream"), eq(false), eq(true), anyLong());
        verify(conversationService).append(eq(100L), eq("它怎么算？"), eq("缓存答案[1]。"),
                eq(citations), eq(false), eq(true), isNull());
        verify(conversationService).maybeSummarize(100L);
    }

    @Test
    void stream_withConversationAndRewrite_appendsAndReportsRewrittenQuery() {
        RecordingSseEmitter recorder = new RecordingSseEmitter();
        ChatService service = new ChatService(retrievalService, rerankService, llmClient,
                defaultProperties(), Runnable::run, new ObjectMapper(),
                conversationService, answerCache, qaMetrics, () -> recorder);
        enableConversation("2", 200L, HISTORY);
        when(conversationService.isRewriteEnabled()).thenReturn(true);
        stubLlm("Recall@k 的计算方式是什么？", "答案[1]");
        FusedChunk chunk = fused(1L, "知识库.md", "Recall@5 衡量是否召回");
        when(retrievalService.retrieve(anyString(), anyInt(), anyInt())).thenReturn(List.of(chunk));
        when(rerankService.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankedChunk(chunk, 0.9, 1, true)));
        doAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            Consumer<String> onDelta = invocation.getArgument(2);
            onDelta.accept("答案[1]");
            return null;
        }).when(llmClient).stream(anyString(), anyString(), any());

        service.stream("它怎么算？", null, "2");

        assertThat(recorder.eventNames).containsExactly("meta", "token", "done");
        assertThat(recorder.payloads.get(0))
                .contains("\"conversationId\":\"200\"")
                .contains("\"rewrittenQuery\":\"Recall@k 的计算方式是什么？\"")
                .contains("\"cached\":false");
        assertThat(recorder.payloads.get(2))
                .contains("\"conversationId\":\"200\"")
                .contains("\"rewrittenQuery\":\"Recall@k 的计算方式是什么？\"");
        verify(retrievalService).retrieve(eq("Recall@k 的计算方式是什么？"), anyInt(), anyInt());
        verify(conversationService).append(eq(200L), eq("它怎么算？"), eq("答案[1]"), anyList(),
                eq(false), eq(false), eq("Recall@k 的计算方式是什么？"));
        assertThat(answerCache.puts).containsExactly("它怎么算？|" + HISTORY + "|5");
    }

    // ================================================================ helpers

    private void enableConversation(String conversationId, long id, String historyPrompt) {
        when(conversationService.isEnabled()).thenReturn(true);
        when(conversationService.getOrCreate(conversationId)).thenReturn(id);
        when(conversationService.loadHistory(id))
                .thenReturn(new ConversationHistory(null, List.of(), historyPrompt));
    }

    /** 桩：改写请求返回 rewriteResult，回答请求返回 answerResult。 */
    private void stubLlm(String rewriteResult, String answerResult) {
        when(llmClient.complete(anyString(), anyString())).thenAnswer(invocation -> {
            String system = invocation.getArgument(0);
            return ChatService.REWRITE_SYSTEM_PROMPT.equals(system) ? rewriteResult : answerResult;
        });
    }

    private static ChatProperties defaultProperties() {
        ChatProperties properties = new ChatProperties();
        properties.setTopK(5);
        properties.setMinScore(0.2);
        properties.setMinVectorScore(0.2);
        properties.setRetrievalCandidates(10);
        return properties;
    }

    /** 内存版缓存：记录 get/put 的键，方便断言缓存键包含 historyPrompt 与 topK。 */
    static class FakeAnswerCache implements AnswerCache {

        final Map<String, CachedAnswer> store = new LinkedHashMap<>();
        final List<String> gets = new ArrayList<>();
        final List<String> puts = new ArrayList<>();

        @Override
        public CachedAnswer get(String question, String historyPrompt, int topK) {
            String key = key(question, historyPrompt, topK);
            gets.add(key);
            return store.get(key);
        }

        @Override
        public void put(String question, String historyPrompt, int topK, CachedAnswer answer) {
            String key = key(question, historyPrompt, topK);
            puts.add(key);
            store.put(key, answer);
        }

        @Override
        public void bumpVersion() {
            store.clear();
        }

        void preload(String question, String historyPrompt, int topK, CachedAnswer answer) {
            store.put(key(question, historyPrompt, topK), answer);
        }

        private static String key(String question, String historyPrompt, int topK) {
            return question + "|" + historyPrompt + "|" + topK;
        }
    }

    /** 记录 SSE 事件的探针：不依赖 Servlet 容器即可断言事件名、数据与完成状态。 */
    static class RecordingSseEmitter extends SseEmitter {

        final List<String> eventNames = new ArrayList<>();
        final List<String> payloads = new ArrayList<>();
        final AtomicBoolean completed = new AtomicBoolean(false);
        private Consumer<Throwable> errorCallback;

        RecordingSseEmitter() {
            super(120_000L);
        }

        @Override
        public void send(SseEventBuilder builder) {
            StringBuilder data = new StringBuilder();
            for (DataWithMediaType part : builder.build()) {
                if (part.getData() != null) {
                    data.append(part.getData());
                }
            }
            payloads.add(data.toString());
            eventNames.add(eventNameOf(data.toString()));
        }

        @Override
        public void onError(Consumer<Throwable> callback) {
            this.errorCallback = callback;
            super.onError(callback);
        }

        void fireError(Throwable error) {
            if (errorCallback != null) {
                errorCallback.accept(error);
            }
        }

        @Override
        public void complete() {
            completed.set(true);
            super.complete();
        }

        /** SSE 事件名编码在事件文本的 {@code event:xxx} 行里，从 payload 中解析，避免依赖内部字段。 */
        private static String eventNameOf(String payload) {
            for (String line : payload.split("\n")) {
                if (line.startsWith("event:")) {
                    return line.substring("event:".length()).trim();
                }
            }
            return null;
        }
    }

    private static FusedChunk fusedWithVector(long chunkId, String documentName, String content, double vectorScore) {
        FusedChunk chunk = fused(chunkId, documentName, content);
        chunk.addVector(1, vectorScore, 0.02);
        return chunk;
    }

    private static FusedChunk fused(long chunkId, String documentName, String content) {
        RetrievedChunk retrieved = new RetrievedChunk();
        retrieved.setChunkId(chunkId);
        retrieved.setDocumentId(chunkId + 100);
        retrieved.setDocumentName(documentName);
        retrieved.setChunkIndex(0);
        retrieved.setHeading("标题");
        retrieved.setContent(content);
        retrieved.setScore(0.5);
        retrieved.setRank(1);
        return new FusedChunk(retrieved);
    }
}
