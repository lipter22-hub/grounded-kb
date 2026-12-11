package com.zhiyuan.kb.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.common.exception.BusinessException;
import com.zhiyuan.kb.config.ChatProperties;
import com.zhiyuan.kb.rerank.RerankService;
import com.zhiyuan.kb.rerank.RerankedChunk;
import com.zhiyuan.kb.retrieval.RetrievalService;
import com.zhiyuan.kb.retrieval.model.FusedChunk;
import com.zhiyuan.kb.retrieval.model.RetrievedChunk;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter.DataWithMediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * ChatService 单元测试：验证引用组装、拒答策略、prompt 拼装与参数校验，不访问数据库与外部服务。
 */
class ChatServiceTest {

    private RetrievalService retrievalService;
    private RerankService rerankService;
    private LlmClient llmClient;
    private ChatService chatService;

    @BeforeEach
    void setUp() {
        retrievalService = mock(RetrievalService.class);
        rerankService = mock(RerankService.class);
        llmClient = mock(LlmClient.class);
        ChatProperties properties = new ChatProperties();
        properties.setTopK(5);
        properties.setMinScore(0.2);
        properties.setRetrievalCandidates(10);
        chatService = new ChatService(retrievalService, rerankService, llmClient,
                properties, Runnable::run, new ObjectMapper());
    }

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
        ArgumentCaptor<String> userPrompt = ArgumentCaptor.forClass(String.class);
        verify(llmClient).complete(anyString(), userPrompt.capture());
        assertThat(userPrompt.getValue())
                .contains("【资料】", "[1]", "[2]", "Recall@k 怎么算？", "知识库.md");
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
        verifyNoInteractions(llmClient);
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

    // ---------------------------------------------------------------- SSE 边界场景

    @Test
    void stream_threadPoolRejected_emitsErrorEventAndCompletes() {
        RecordingSseEmitter recorder = new RecordingSseEmitter();
        ChatService service = new ChatService(retrievalService, rerankService, llmClient,
                defaultProperties(), command -> {
                    throw new java.util.concurrent.RejectedExecutionException("pool full");
                }, new ObjectMapper(), () -> recorder);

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
                defaultProperties(), Runnable::run, new ObjectMapper(), () -> recorder);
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
    }

    // ---------------------------------------------------------------- helpers

    private static ChatProperties defaultProperties() {
        ChatProperties properties = new ChatProperties();
        properties.setTopK(5);
        properties.setMinScore(0.2);
        properties.setMinVectorScore(0.2);
        properties.setRetrievalCandidates(10);
        return properties;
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
