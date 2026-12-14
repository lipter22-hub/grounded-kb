package com.zhiyuan.kb.conversation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.chat.ChatCitation;
import com.zhiyuan.kb.chat.LlmClient;
import com.zhiyuan.kb.common.exception.BusinessException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * ConversationService 单元测试（纯逻辑 + mock ConversationRepository）：会话创建、历史拼装、
 * 消息追加（含元数据序列化）、阈值摘要、详情查询（404/元数据还原）与各种失败降级。
 */
@ExtendWith(MockitoExtension.class)
class ConversationServiceTest {

    private static final OffsetDateTime T0 = OffsetDateTime.parse("2026-12-14T12:00:00+08:00");

    @Mock
    private ConversationRepository repository;

    private final ObjectMapper objectMapper = new ObjectMapper();

    // ---------------------------------------------------------------- 会话创建

    @Test
    void getOrCreate_existingId_reusesConversation() {
        ConversationService service = service(enabledProps(), null);
        when(repository.findConversation(5L)).thenReturn(Optional.of(conversation(5L, null, 0)));

        assertThat(service.getOrCreate("5")).isEqualTo(5L);
        assertThat(service.getOrCreate(" 5 ")).isEqualTo(5L);

        verify(repository, never()).createConversation();
    }

    @Test
    void getOrCreate_missingId_createsNewConversation() {
        ConversationService service = service(enabledProps(), null);
        when(repository.findConversation(9L)).thenReturn(Optional.empty());
        when(repository.createConversation()).thenReturn(123L);

        assertThat(service.getOrCreate("9")).isEqualTo(123L);
        verify(repository).createConversation();
    }

    @Test
    void getOrCreate_blankInvalidOrNegativeId_createsNewConversationWithoutLookup() {
        ConversationService service = service(enabledProps(), null);
        when(repository.createConversation()).thenReturn(42L);

        assertThat(service.getOrCreate(null)).isEqualTo(42L);
        assertThat(service.getOrCreate("   ")).isEqualTo(42L);
        assertThat(service.getOrCreate("not-a-number")).isEqualTo(42L);
        assertThat(service.getOrCreate("-1")).isEqualTo(42L);
        assertThat(service.getOrCreate("0")).isEqualTo(42L);

        verify(repository, times(5)).createConversation();
        verify(repository, never()).findConversation(anyLong());
    }

    @Test
    void getOrCreate_lookupFailure_createsNewConversation() {
        ConversationService service = service(enabledProps(), null);
        when(repository.findConversation(7L)).thenThrow(new RuntimeException("db down"));
        when(repository.createConversation()).thenReturn(8L);

        assertThat(service.getOrCreate("7")).isEqualTo(8L);
    }

    @Test
    void getOrCreate_disabled_returnsNullAndTouchesNothing() {
        ConversationService service = service(disabledProps(), null);

        assertThat(service.getOrCreate("5")).isNull();
        assertThat(service.getOrCreate(null)).isNull();

        verifyNoInteractions(repository);
    }

    @Test
    void isEnabled_and_isRewriteEnabled_reflectProperties() {
        ConversationService enabled = service(enabledProps(), null);
        assertThat(enabled.isEnabled()).isTrue();
        assertThat(enabled.isRewriteEnabled()).isTrue();

        ConversationProperties rewriteOff = enabledProps();
        rewriteOff.setRewriteEnabled(false);
        ConversationService noRewrite = service(rewriteOff, null);
        assertThat(noRewrite.isEnabled()).isTrue();
        assertThat(noRewrite.isRewriteEnabled()).isFalse();

        assertThat(service(disabledProps(), null).isRewriteEnabled()).isFalse();
    }

    // ---------------------------------------------------------------- 历史加载

    @Test
    void loadHistory_disabled_returnsEmptyWithoutRepositoryAccess() {
        ConversationService service = service(disabledProps(), null);

        ConversationHistory history = service.loadHistory(1L);

        assertThat(history.summary()).isNull();
        assertThat(history.recentMessages()).isEmpty();
        assertThat(history.historyPrompt()).isEmpty();
        assertThat(history.isEmpty()).isTrue();
        verifyNoInteractions(repository);
    }

    @Test
    void loadHistory_conversationMissing_returnsEmptyHistory() {
        ConversationService service = service(enabledProps(), null);
        when(repository.findConversation(9L)).thenReturn(Optional.empty());

        ConversationHistory history = service.loadHistory(9L);

        assertThat(history.isEmpty()).isTrue();
        verify(repository, never()).listMessagesAfter(anyLong(), anyLong());
    }

    @Test
    void loadHistory_combinesSummaryAndRecentMessagesIntoPrompt() {
        ConversationService service = service(enabledProps(), null);
        when(repository.findConversation(1L)).thenReturn(Optional.of(conversation(1L, "旧摘要", 0)));
        when(repository.listMessagesAfter(1L, 0L)).thenReturn(List.of(
                message(1, "user", "什么是 RRF？", null),
                message(2, "assistant", "RRF 是倒数排名融合 [1]", "[]"),
                message(3, "user", "它和加权求和比呢？", null),
                message(4, "assistant", "RRF 无需调权重 [1]", "[]")));

        ConversationHistory history = service.loadHistory(1L);

        assertThat(history.summary()).isEqualTo("旧摘要");
        assertThat(history.recentMessages()).extracting(MessageRow::id).containsExactly(1L, 2L, 3L, 4L);
        assertThat(history.historyPrompt()).isEqualTo(
                "【历史摘要】\n旧摘要\n\n"
                        + "【历史对话】\n"
                        + "用户：什么是 RRF？\n"
                        + "助手：RRF 是倒数排名融合 [1]\n"
                        + "用户：它和加权求和比呢？\n"
                        + "助手：RRF 无需调权重 [1]");
        assertThat(history.isEmpty()).isFalse();
    }

    @Test
    void loadHistory_keepsOnlyLastMaxHistoryMessages() {
        ConversationProperties props = enabledProps();
        props.setMaxHistoryMessages(4);
        ConversationService service = service(props, null);
        when(repository.findConversation(2L)).thenReturn(Optional.of(conversation(2L, null, 0)));
        when(repository.listMessagesAfter(2L, 0L)).thenReturn(List.of(
                message(1, "user", "问题1", null),
                message(2, "assistant", "回答1", "[]"),
                message(3, "user", "问题2", null),
                message(4, "assistant", "回答2", "[]"),
                message(5, "user", "问题3", null),
                message(6, "assistant", "回答3", "[]")));

        ConversationHistory history = service.loadHistory(2L);

        assertThat(history.recentMessages()).extracting(MessageRow::id).containsExactly(3L, 4L, 5L, 6L);
        assertThat(history.historyPrompt())
                .doesNotContain("问题1", "回答1")
                .contains("用户：问题2", "助手：回答2", "用户：问题3", "助手：回答3");
    }

    @Test
    void loadHistory_honorsSummarizedUntilCursor() {
        ConversationService service = service(enabledProps(), null);
        when(repository.findConversation(3L)).thenReturn(Optional.of(conversation(3L, "摘要", 5)));
        when(repository.listMessagesAfter(3L, 5L)).thenReturn(List.of(
                message(6, "user", "新问题", null),
                message(7, "assistant", "新回答", "[]")));

        ConversationHistory history = service.loadHistory(3L);

        verify(repository).listMessagesAfter(3L, 5L);
        assertThat(history.summary()).isEqualTo("摘要");
        assertThat(history.historyPrompt())
                .isEqualTo("【历史摘要】\n摘要\n\n【历史对话】\n用户：新问题\n助手：新回答");
    }

    @Test
    void loadHistory_nonPositiveMaxHistoryMessages_fallsBackToDefault() {
        // 配置非法（<=0）时回退到默认值 6，而不是截成 1 条；两条消息都保留
        ConversationProperties props = enabledProps();
        props.setMaxHistoryMessages(0);
        ConversationService service = service(props, null);
        when(repository.findConversation(4L)).thenReturn(Optional.of(conversation(4L, null, 0)));
        when(repository.listMessagesAfter(4L, 0L)).thenReturn(List.of(
                message(1, "user", "旧问题", null),
                message(2, "assistant", "最新回答", "[]")));

        ConversationHistory history = service.loadHistory(4L);

        assertThat(history.recentMessages()).extracting(MessageRow::id).containsExactly(1L, 2L);
        assertThat(history.historyPrompt())
                .isEqualTo("【历史对话】\n用户：旧问题\n助手：最新回答");
    }

    @Test
    void buildHistoryPrompt_skipsBlankSectionsAndBlankMessages() {
        assertThat(ConversationService.buildHistoryPrompt(null, List.of())).isEmpty();
        assertThat(ConversationService.buildHistoryPrompt("  ", List.of())).isEmpty();
        assertThat(ConversationService.buildHistoryPrompt(" 摘要 ", null)).isEqualTo("【历史摘要】\n摘要");
        assertThat(ConversationService.buildHistoryPrompt(null, List.of(
                message(1, "user", "  问题  ", null),
                message(2, "assistant", "   ", "[]"),
                message(3, "assistant", "回答", "[]"))))
                .isEqualTo("【历史对话】\n用户：问题\n助手：回答");
    }

    // ---------------------------------------------------------------- 追加消息

    @Test
    void append_disabled_doesNothing() {
        ConversationService service = service(disabledProps(), null);

        service.append(1L, "问题", "回答[1]", List.of(citation(1, 101L, "评测体系.md")));

        verifyNoInteractions(repository);
    }

    @Test
    void append_enabled_writesUserThenAssistantWithCitationsAndMetadata() throws Exception {
        ConversationService service = service(enabledProps(), null);
        ChatCitation citation = citation(1, 101L, "评测体系.md");

        service.append(1L, "问题", "回答[1]", List.of(citation), false, true, "改写后的问题");

        InOrder order = Mockito.inOrder(repository);
        order.verify(repository).appendMessage(1L, "user", "问题", null);
        ArgumentCaptor<String> jsonCaptor = ArgumentCaptor.forClass(String.class);
        order.verify(repository).appendMessage(eq(1L), eq("assistant"), eq("回答[1]"), jsonCaptor.capture());
        order.verify(repository).touch(1L);

        JsonNode json = objectMapper.readTree(jsonCaptor.getValue());
        assertThat(json.path("citations").isArray()).isTrue();
        assertThat(json.path("citations")).hasSize(1);
        JsonNode node = json.path("citations").get(0);
        assertThat(node.path("index").asInt()).isEqualTo(1);
        assertThat(node.path("chunkId").asLong()).isEqualTo(101L);
        assertThat(node.path("documentId").asLong()).isEqualTo(1L);
        assertThat(node.path("documentName").asText()).isEqualTo("评测体系.md");
        assertThat(node.path("chunkIndex").asInt()).isEqualTo(0);
        assertThat(node.path("heading").asText()).isEqualTo("标题");
        assertThat(node.path("content").asText()).isEqualTo("原文");
        assertThat(json.path("refused").asBoolean()).isFalse();
        assertThat(json.path("cached").asBoolean()).isTrue();
        assertThat(json.path("rewrittenQuery").asText()).isEqualTo("改写后的问题");
    }

    @Test
    void append_fourArgOverload_storesPlainCitationsArrayWithoutMetadata() throws Exception {
        ConversationService service = service(enabledProps(), null);

        service.append(2L, "问题", "回答[1]", List.of(citation(1, 101L, "评测体系.md")));

        ArgumentCaptor<String> jsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(repository).appendMessage(eq(2L), eq("user"), eq("问题"), eq(null));
        verify(repository).appendMessage(eq(2L), eq("assistant"), eq("回答[1]"), jsonCaptor.capture());
        verify(repository).touch(2L);

        JsonNode json = objectMapper.readTree(jsonCaptor.getValue());
        assertThat(json.isArray()).isTrue();
        assertThat(json).hasSize(1);
        assertThat(json.get(0).path("documentName").asText()).isEqualTo("评测体系.md");
    }

    @Test
    void append_nullAnswerAndCitations_areStoredAsEmptyStrings() throws Exception {
        ConversationService service = service(enabledProps(), null);

        service.append(3L, "问题", null, null);

        ArgumentCaptor<String> jsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(repository).appendMessage(3L, "user", "问题", null);
        verify(repository).appendMessage(eq(3L), eq("assistant"), eq(""), jsonCaptor.capture());
        assertThat(objectMapper.readTree(jsonCaptor.getValue()).isArray()).isTrue();
        assertThat(objectMapper.readTree(jsonCaptor.getValue())).isEmpty();
    }

    @Test
    void append_repositoryFailure_isSwallowed() {
        ConversationService service = service(enabledProps(), null);
        doThrow(new RuntimeException("db down"))
                .when(repository).appendMessage(anyLong(), anyString(), anyString(), eq(null));

        assertThatCode(() -> service.append(1L, "问题", "回答", List.of())).doesNotThrowAnyException();
        verify(repository, never()).touch(anyLong());
    }

    // ---------------------------------------------------------------- 摘要

    @Test
    void maybeSummarize_disabled_doesNothing() {
        ConversationService service = service(disabledProps(), null);

        service.maybeSummarize(1L);

        verifyNoInteractions(repository);
    }

    @Test
    void maybeSummarize_conversationMissing_returnsQuietly() {
        LlmClient llm = mock(LlmClient.class);
        ConversationService service = service(enabledProps(), llm);
        when(repository.findConversation(9L)).thenReturn(Optional.empty());

        service.maybeSummarize(9L);

        verifyNoInteractions(llm);
        verify(repository, never()).updateSummary(anyLong(), anyString(), anyLong());
    }

    @Test
    void maybeSummarize_belowThreshold_doesNotCallLlmOrUpdate() {
        LlmClient llm = mock(LlmClient.class);
        ConversationService service = service(enabledProps(), llm);
        when(repository.findConversation(1L)).thenReturn(Optional.of(conversation(1L, null, 0)));
        when(repository.listMessagesAfter(1L, 0L)).thenReturn(List.of(
                message(1, "user", "问题1", null),
                message(2, "assistant", "回答1", "[]"),
                message(3, "user", "问题2", null)));

        service.maybeSummarize(1L);

        verifyNoInteractions(llm);
        verify(repository, never()).updateSummary(anyLong(), anyString(), anyLong());
    }

    @Test
    void maybeSummarize_thresholdReached_summarizesOlderMessagesAndAdvancesCursor() {
        LlmClient llm = mock(LlmClient.class);
        ConversationService service = service(enabledProps(), llm);
        when(repository.findConversation(1L)).thenReturn(Optional.of(conversation(1L, null, 0)));
        when(repository.listMessagesAfter(1L, 0L)).thenReturn(List.of(
                message(1, "user", "问题1", null),
                message(2, "assistant", "回答1", "[]"),
                message(3, "user", "问题2", null),
                message(4, "assistant", "回答2", "[]"),
                message(5, "user", "问题3", null),
                message(6, "assistant", "回答3", "[]")));
        String expectedInput = "【新增对话】\n用户：问题1\n助手：回答1\n用户：问题2\n助手：回答2";
        when(llm.complete(ConversationService.SUMMARY_SYSTEM_PROMPT, expectedInput)).thenReturn(" 新摘要 ");

        service.maybeSummarize(1L);

        verify(llm).complete(ConversationService.SUMMARY_SYSTEM_PROMPT, expectedInput);
        // 保留最后 summaryKeep=2 条原文（id 5、6），摘要覆盖 id 1~4，游标推进到最后被摘要消息 id=4
        verify(repository).updateSummary(1L, "新摘要", 4L);
    }

    @Test
    void maybeSummarize_existingSummary_isMergedIntoInput() {
        LlmClient llm = mock(LlmClient.class);
        ConversationService service = service(enabledProps(), llm);
        when(repository.findConversation(1L)).thenReturn(Optional.of(conversation(1L, "旧摘要", 0)));
        when(repository.listMessagesAfter(1L, 0L)).thenReturn(List.of(
                message(10, "user", "问题1", null),
                message(11, "assistant", "回答1", "[]"),
                message(12, "user", "问题2", null),
                message(13, "assistant", "回答2", "[]")));
        String expectedInput = "【已有摘要】\n旧摘要\n\n【新增对话】\n用户：问题1\n助手：回答1";
        when(llm.complete(ConversationService.SUMMARY_SYSTEM_PROMPT, expectedInput)).thenReturn("合并后的摘要");

        service.maybeSummarize(1L);

        verify(repository).updateSummary(1L, "合并后的摘要", 11L);
    }

    @Test
    void maybeSummarize_keepClampedBelowThreshold() {
        ConversationProperties props = enabledProps();
        props.setSummaryThreshold(4);
        props.setSummaryKeep(10); // 非法/过大：夹取到 threshold-1=3
        LlmClient llm = mock(LlmClient.class);
        ConversationService service = service(props, llm);
        when(repository.findConversation(1L)).thenReturn(Optional.of(conversation(1L, null, 0)));
        when(repository.listMessagesAfter(1L, 0L)).thenReturn(List.of(
                message(1, "user", "问题1", null),
                message(2, "assistant", "回答1", "[]"),
                message(3, "user", "问题2", null),
                message(4, "assistant", "回答2", "[]")));
        when(llm.complete(eq(ConversationService.SUMMARY_SYSTEM_PROMPT), anyString())).thenReturn("摘要");

        service.maybeSummarize(1L);

        // keep=3 → 只摘要第一条（id=1）
        verify(repository).updateSummary(1L, "摘要", 1L);
    }

    @Test
    void maybeSummarize_withoutLlmClient_skipsSummary() {
        ConversationService service = service(enabledProps(), null);
        when(repository.findConversation(1L)).thenReturn(Optional.of(conversation(1L, null, 0)));
        when(repository.listMessagesAfter(1L, 0L)).thenReturn(List.of(
                message(1, "user", "问题1", null),
                message(2, "assistant", "回答1", "[]"),
                message(3, "user", "问题2", null),
                message(4, "assistant", "回答2", "[]")));

        assertThatCode(() -> service.maybeSummarize(1L)).doesNotThrowAnyException();

        verify(repository, never()).updateSummary(anyLong(), anyString(), anyLong());
    }

    @Test
    void maybeSummarize_blankSummary_doesNotUpdate() {
        LlmClient llm = mock(LlmClient.class);
        ConversationService service = service(enabledProps(), llm);
        when(repository.findConversation(1L)).thenReturn(Optional.of(conversation(1L, null, 0)));
        when(repository.listMessagesAfter(1L, 0L)).thenReturn(fourMessages());
        when(llm.complete(eq(ConversationService.SUMMARY_SYSTEM_PROMPT), anyString())).thenReturn("   ");

        service.maybeSummarize(1L);

        verify(repository, never()).updateSummary(anyLong(), anyString(), anyLong());
    }

    @Test
    void maybeSummarize_llmFailure_isSwallowed() {
        LlmClient llm = mock(LlmClient.class);
        ConversationService service = service(enabledProps(), llm);
        when(repository.findConversation(1L)).thenReturn(Optional.of(conversation(1L, null, 0)));
        when(repository.listMessagesAfter(1L, 0L)).thenReturn(fourMessages());
        when(llm.complete(eq(ConversationService.SUMMARY_SYSTEM_PROMPT), anyString()))
                .thenThrow(new RuntimeException("llm timeout"));

        assertThatCode(() -> service.maybeSummarize(1L)).doesNotThrowAnyException();

        verify(repository, never()).updateSummary(anyLong(), anyString(), anyLong());
    }

    @Test
    void maybeSummarize_updateFailure_isSwallowed() {
        LlmClient llm = mock(LlmClient.class);
        ConversationService service = service(enabledProps(), llm);
        when(repository.findConversation(1L)).thenReturn(Optional.of(conversation(1L, null, 0)));
        when(repository.listMessagesAfter(1L, 0L)).thenReturn(fourMessages());
        when(llm.complete(eq(ConversationService.SUMMARY_SYSTEM_PROMPT), anyString())).thenReturn("摘要");
        doThrow(new RuntimeException("db down")).when(repository).updateSummary(anyLong(), anyString(), anyLong());

        assertThatCode(() -> service.maybeSummarize(1L)).doesNotThrowAnyException();
    }

    @Test
    void buildSummaryInput_truncatesOverlongInput() {
        String longContent = "a".repeat(9000);
        String input = ConversationService.buildSummaryInput(null, List.of(new MessageRow(1L, 1L, "user", longContent,
                null, T0)));

        assertThat(input).startsWith("【新增对话】\n用户：");
        assertThat(input).endsWith("\n…（内容过长已截断）");
        assertThat(input.length()).isEqualTo(ConversationService.MAX_SUMMARY_INPUT_CHARS + "\n…（内容过长已截断）".length());
    }

    // ---------------------------------------------------------------- 会话详情

    @Test
    void getDetail_disabled_throws404() {
        ConversationService service = service(disabledProps(), null);

        assertThatThrownBy(() -> service.getDetail(1L))
                .isInstanceOf(BusinessException.class)
                .hasMessage("会话功能未启用")
                .satisfies(e -> {
                    BusinessException ex = (BusinessException) e;
                    assertThat(ex.getStatus().value()).isEqualTo(404);
                    assertThat(ex.getCode()).isEqualTo(404);
                });
        verifyNoInteractions(repository);
    }

    @Test
    void getDetail_conversationMissing_throws404() {
        ConversationService service = service(enabledProps(), null);
        when(repository.findConversation(9L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.getDetail(9L))
                .isInstanceOf(BusinessException.class)
                .hasMessage("会话不存在")
                .satisfies(e -> assertThat(((BusinessException) e).getCode()).isEqualTo(404));
        verify(repository, never()).listMessages(anyLong());
    }

    @Test
    void getDetail_restoresCitationsAndMetadataFromBothJsonFormats() throws Exception {
        ConversationService service = service(enabledProps(), null);
        when(repository.findConversation(7L)).thenReturn(Optional.of(conversation(7L, " 摘要 ", 6)));
        String envelope = objectMapper.writeValueAsString(java.util.Map.of(
                "citations", List.of(citation(1, 101L, "评测体系.md")),
                "refused", false,
                "cached", true,
                "rewrittenQuery", "改写后的问题"));
        String legacyArray = "[{\"index\":1,\"chunkId\":102,\"documentId\":2,\"documentName\":\"部署手册.md\","
                + "\"chunkIndex\":1,\"heading\":\"标题\",\"content\":\"内容\"}]";
        when(repository.listMessages(7L)).thenReturn(List.of(
                new MessageRow(1L, 7L, "user", "问题", null, T0),
                new MessageRow(2L, 7L, "assistant", "回答[1]", envelope, T0.plusSeconds(1)),
                new MessageRow(3L, 7L, "user", "追问", "[]", T0.plusSeconds(2)),
                new MessageRow(4L, 7L, "assistant", "旧回答[1]", legacyArray, T0.plusSeconds(3)),
                new MessageRow(5L, 7L, "assistant", "坏数据", "not-json", T0.plusSeconds(4))));

        ConversationDetail detail = service.getDetail(7L);

        assertThat(detail.conversationId()).isEqualTo(7L);
        assertThat(detail.summary()).isEqualTo("摘要");
        List<MessageView> messages = detail.messages();
        assertThat(messages).hasSize(5);

        MessageView user = messages.get(0);
        assertThat(user.role()).isEqualTo("user");
        assertThat(user.content()).isEqualTo("问题");
        assertThat(user.citations()).isEmpty();
        assertThat(user.createdAt()).isEqualTo(T0);
        assertThat(user.refused()).isNull();
        assertThat(user.cached()).isNull();
        assertThat(user.rewrittenQuery()).isNull();

        MessageView assistant = messages.get(1);
        assertThat(assistant.role()).isEqualTo("assistant");
        assertThat(assistant.content()).isEqualTo("回答[1]");
        assertThat(assistant.citations()).hasSize(1);
        ChatCitation citation = assistant.citations().get(0);
        assertThat(citation.index()).isEqualTo(1);
        assertThat(citation.chunkId()).isEqualTo(101L);
        assertThat(citation.documentId()).isEqualTo(1L);
        assertThat(citation.documentName()).isEqualTo("评测体系.md");
        assertThat(citation.chunkIndex()).isEqualTo(0);
        assertThat(citation.heading()).isEqualTo("标题");
        assertThat(citation.content()).isEqualTo("原文");
        assertThat(assistant.refused()).isFalse();
        assertThat(assistant.cached()).isTrue();
        assertThat(assistant.rewrittenQuery()).isEqualTo("改写后的问题");
        assertThat(assistant.createdAt()).isEqualTo(T0.plusSeconds(1));

        // user 消息即使 citations 列有内容也不还原引用/元数据
        MessageView userWithJson = messages.get(2);
        assertThat(userWithJson.role()).isEqualTo("user");
        assertThat(userWithJson.citations()).isEmpty();
        assertThat(userWithJson.refused()).isNull();

        // 旧格式：纯引用数组，元数据为 null
        MessageView legacy = messages.get(3);
        assertThat(legacy.citations()).hasSize(1);
        assertThat(legacy.citations().get(0).chunkId()).isEqualTo(102L);
        assertThat(legacy.citations().get(0).documentName()).isEqualTo("部署手册.md");
        assertThat(legacy.refused()).isNull();
        assertThat(legacy.cached()).isNull();
        assertThat(legacy.rewrittenQuery()).isNull();

        // 非法 JSON 降级为空引用、不抛错
        MessageView broken = messages.get(4);
        assertThat(broken.content()).isEqualTo("坏数据");
        assertThat(broken.citations()).isEmpty();
        assertThat(broken.refused()).isNull();
    }

    // ---------------------------------------------------------------- helpers

    private ConversationService service(ConversationProperties props, LlmClient llm) {
        return new ConversationService(repository, props, objectMapper, Optional.ofNullable(llm));
    }

    private static ConversationProperties enabledProps() {
        ConversationProperties props = new ConversationProperties();
        props.setEnabled(true);
        props.setMaxHistoryMessages(6);
        props.setSummaryThreshold(4);
        props.setSummaryKeep(2);
        props.setRewriteEnabled(true);
        return props;
    }

    private static ConversationProperties disabledProps() {
        ConversationProperties props = enabledProps();
        props.setEnabled(false);
        return props;
    }

    private static ConversationRow conversation(long id, String summary, long summarizedUntil) {
        return new ConversationRow(id, summary, summarizedUntil, T0, T0);
    }

    private static MessageRow message(long id, String role, String content, String citationsJson) {
        return new MessageRow(id, 1L, role, content, citationsJson, T0.plusSeconds(id));
    }

    private static ChatCitation citation(int index, long chunkId, String documentName) {
        return new ChatCitation(index, chunkId, 1L, documentName, 0, "标题", "原文");
    }

    /** 4 条消息（阈值 4、保留 2 → 摘要前 2 条）。 */
    private static List<MessageRow> fourMessages() {
        List<MessageRow> messages = new ArrayList<>();
        messages.add(new MessageRow(1L, 1L, "user", "问题1", null, T0));
        messages.add(new MessageRow(2L, 1L, "assistant", "回答1", "[]", T0));
        messages.add(new MessageRow(3L, 1L, "user", "问题2", null, T0));
        messages.add(new MessageRow(4L, 1L, "assistant", "回答2", "[]", T0));
        return messages;
    }
}
