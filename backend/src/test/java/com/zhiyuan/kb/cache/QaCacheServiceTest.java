package com.zhiyuan.kb.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.chat.ChatCitation;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

/**
 * QaCacheService 单元测试：mock StringRedisTemplate/ValueOperations，覆盖命中/未命中/脏数据/
 * 反序列化失败、TTL 正负与默认回退、版本自增以及 Redis 异常降级（不抛异常）。
 */
class QaCacheServiceTest {

    private static final String VERSION_KEY = "kb:cache:version";

    private StringRedisTemplate redisTemplate;
    private ValueOperations<String, String> valueOps;
    private ObjectMapper objectMapper;
    private CacheProperties properties;
    private QaCacheService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redisTemplate = mock(StringRedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        objectMapper = new ObjectMapper();
        properties = new CacheProperties();
        properties.setTtlSeconds(3600);
        properties.setNegativeTtlSeconds(60);
        service = new QaCacheService(redisTemplate, objectMapper, properties);
    }

    // ---------- get ----------

    @Test
    void getHitReturnsDeserializedAnswer() throws Exception {
        CachedAnswer expected = new CachedAnswer(false, "知源知识库是一个 RAG 问答平台。",
                List.of(new ChatCitation(1, 11L, 7L, "架构说明.md", 3, "整体架构", "知源知识库采用 RAG 架构……")));
        String key = QaCacheService.answerKey("7", "知源知识库是什么？", "用户: 你好", 5);
        when(valueOps.get(VERSION_KEY)).thenReturn("7");
        when(valueOps.get(key)).thenReturn(objectMapper.writeValueAsString(expected));

        CachedAnswer actual = service.get("知源知识库是什么？", "用户: 你好", 5);

        assertThat(actual).isEqualTo(expected);
        assertThat(key).startsWith("kb:answer:7:").hasSize("kb:answer:7:".length() + 64);
        verify(valueOps).get(VERSION_KEY);
        verify(valueOps).get(key);
    }

    @Test
    void getMissReturnsNull() {
        String key = QaCacheService.answerKey("3", "问题", "", 4);
        when(valueOps.get(VERSION_KEY)).thenReturn("3");
        when(valueOps.get(key)).thenReturn(null);

        assertThat(service.get("问题", "", 4)).isNull();
    }

    @Test
    void getUsesVersionZeroWhenVersionKeyMissing() throws Exception {
        CachedAnswer expected = new CachedAnswer(false, "答案", List.of());
        String key = QaCacheService.answerKey("0", "问题", null, 5);
        when(valueOps.get(VERSION_KEY)).thenReturn(null);
        when(valueOps.get(key)).thenReturn(objectMapper.writeValueAsString(expected));

        CachedAnswer actual = service.get("问题", null, 5);

        assertThat(actual).isEqualTo(expected);
        assertThat(key).startsWith("kb:answer:0:");
    }

    @Test
    void getReturnsNullWhenJsonIsBroken() {
        String key = QaCacheService.answerKey("2", "问题", "历史", 5);
        when(valueOps.get(VERSION_KEY)).thenReturn("2");
        when(valueOps.get(key)).thenReturn("{not-valid-json");

        assertThat(service.get("问题", "历史", 5)).isNull();
    }

    @Test
    void getReturnsNullWhenCachedAnswerIsIncomplete() {
        String key = QaCacheService.answerKey("2", "问题", "", 5);
        when(valueOps.get(VERSION_KEY)).thenReturn("2");
        when(valueOps.get(key)).thenReturn("{\"refused\":false,\"answer\":\"\",\"citations\":[]}");

        assertThat(service.get("问题", "", 5)).isNull();
    }

    @Test
    void getNormalizesNullCitationsToEmptyList() {
        String key = QaCacheService.answerKey("2", "问题", "", 5);
        when(valueOps.get(VERSION_KEY)).thenReturn("2");
        when(valueOps.get(key)).thenReturn("{\"refused\":true,\"answer\":\"知识库中没有找到相关内容\",\"citations\":null}");

        CachedAnswer actual = service.get("问题", "", 5);

        assertThat(actual).isNotNull();
        assertThat(actual.refused()).isTrue();
        assertThat(actual.answer()).isEqualTo("知识库中没有找到相关内容");
        assertThat(actual.citations()).isEmpty();
    }

    @Test
    void getDegradesToNullWhenRedisFails() {
        when(valueOps.get(anyString())).thenThrow(new RedisConnectionFailureException("Redis down"));

        assertThatCode(() -> assertThat(service.get("问题", "历史", 5)).isNull()).doesNotThrowAnyException();
    }

    @Test
    void getDegradesToNullWhenVersionReadFails() {
        when(valueOps.get(VERSION_KEY)).thenThrow(new RedisConnectionFailureException("Redis down"));

        assertThat(service.get("问题", "历史", 5)).isNull();
    }

    // ---------- put ----------

    @Test
    @SuppressWarnings("unchecked")
    void putStoresJsonWithPositiveTtl() throws Exception {
        CachedAnswer answer = new CachedAnswer(false, "答案文本",
                List.of(new ChatCitation(1, 21L, 8L, "手册.pdf", 0, "概述", "原文内容")));
        String key = QaCacheService.answerKey("5", "问题", "历史", 6);
        when(valueOps.get(VERSION_KEY)).thenReturn("5");

        service.put("问题", "历史", 6, answer);

        ArgumentCaptor<String> jsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(valueOps).set(eq(key), jsonCaptor.capture(), eq(Duration.ofSeconds(3600)));
        assertThat(objectMapper.readValue(jsonCaptor.getValue(), CachedAnswer.class)).isEqualTo(answer);
    }

    @Test
    void putUsesNegativeTtlForRefusedAnswer() {
        CachedAnswer refused = new CachedAnswer(true, "知识库中没有找到相关内容", List.of());
        String key = QaCacheService.answerKey("5", "问题", "", 5);
        when(valueOps.get(VERSION_KEY)).thenReturn("5");

        service.put("问题", "", 5, refused);

        verify(valueOps).set(eq(key), anyString(), eq(Duration.ofSeconds(60)));
    }

    @Test
    void putFallsBackToDefaultTtlWhenConfiguredNonPositive() {
        properties.setTtlSeconds(0);
        properties.setNegativeTtlSeconds(-10);
        String key = QaCacheService.answerKey("5", "问题", "", 5);
        when(valueOps.get(VERSION_KEY)).thenReturn("5");

        service.put("问题", "", 5, new CachedAnswer(false, "答案", List.of()));
        verify(valueOps).set(eq(key), anyString(), eq(Duration.ofSeconds(3600)));

        service.put("问题", "", 5, new CachedAnswer(true, "拒答", List.of()));
        verify(valueOps).set(eq(key), anyString(), eq(Duration.ofSeconds(60)));
    }

    @Test
    void putIgnoresNullAnswerWithoutTouchingRedis() {
        service.put("问题", "", 5, null);

        verifyNoInteractions(redisTemplate);
    }

    @Test
    void putSwallowsRedisFailure() {
        when(valueOps.get(VERSION_KEY)).thenReturn("5");
        doThrow(new RedisConnectionFailureException("Redis down"))
                .when(valueOps).set(anyString(), anyString(), any(Duration.class));

        assertThatCode(() -> service.put("问题", "", 5, new CachedAnswer(false, "答案", List.of())))
                .doesNotThrowAnyException();
    }

    @Test
    void putSwallowsVersionReadFailure() {
        when(valueOps.get(VERSION_KEY)).thenThrow(new RedisConnectionFailureException("Redis down"));

        assertThatCode(() -> service.put("问题", "", 5, new CachedAnswer(false, "答案", List.of())))
                .doesNotThrowAnyException();
        verify(valueOps, never()).set(anyString(), anyString(), any(Duration.class));
    }

    // ---------- bumpVersion ----------

    @Test
    void bumpVersionIncrementsVersionKey() {
        service.bumpVersion();

        verify(valueOps).increment(VERSION_KEY);
    }

    @Test
    void bumpVersionSwallowsRedisFailure() {
        when(valueOps.increment(VERSION_KEY)).thenThrow(new RedisConnectionFailureException("Redis down"));

        assertThatCode(service::bumpVersion).doesNotThrowAnyException();
    }

    // ---------- key / hash / ttl ----------

    @Test
    void answerKeyIsStableAndSensitiveToEveryInput() {
        String base = QaCacheService.answerKey("1", "问题", "历史", 5);

        assertThat(QaCacheService.answerKey("1", "问题", "历史", 5)).isEqualTo(base);
        assertThat(base).matches("kb:answer:1:[0-9a-f]{64}");
        assertThat(QaCacheService.answerKey("2", "问题", "历史", 5)).isNotEqualTo(base);
        assertThat(QaCacheService.answerKey("1", "另一个问题", "历史", 5)).isNotEqualTo(base);
        assertThat(QaCacheService.answerKey("1", "问题", "另一段历史", 5)).isNotEqualTo(base);
        assertThat(QaCacheService.answerKey("1", "问题", "历史", 6)).isNotEqualTo(base);
    }

    @Test
    void nullQuestionAndHistoryAreTreatedAsEmptyStrings() {
        assertThat(QaCacheService.answerKey("1", null, null, 3))
                .isEqualTo(QaCacheService.answerKey("1", "", "", 3));
        assertThat(QaCacheService.hashInput("问题", "历史", 5)).isEqualTo("问题\n历史\n5");
        assertThat(QaCacheService.hashInput(null, null, 3)).isEqualTo("\n\n3");
    }

    @Test
    void ttlSecondsForSelectsNormalOrNegativeTtl() {
        assertThat(service.ttlSecondsFor(new CachedAnswer(false, "a", List.of()))).isEqualTo(3600);
        assertThat(service.ttlSecondsFor(new CachedAnswer(true, "r", List.of()))).isEqualTo(60);
    }
}
