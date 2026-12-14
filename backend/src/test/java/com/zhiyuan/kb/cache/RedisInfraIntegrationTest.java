package com.zhiyuan.kb.cache;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.chat.ChatCitation;
import com.zhiyuan.kb.common.ratelimit.RateLimitDecision;
import com.zhiyuan.kb.common.ratelimit.RedisSlidingWindowRateLimiter;
import com.zhiyuan.kb.common.ratelimit.SlidingWindowRateLimiter;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 真实 Redis 集成测试：验证 {@link QaCacheService} 的键设计/TTL/版本失效，以及
 * {@link RedisSlidingWindowRateLimiter} 的 Lua 滑动窗口在真实 Redis 上的行为。
 *
 * <p>使用 Testcontainers 启动 redis:7-alpine；无 Docker 环境自动跳过（与项目内其他
 * {@code *IntegrationTest} 一致）。不依赖 Spring 上下文，直接手建 Lettuce 连接工厂，
 * 避免影响 Spring Boot 测试配置。</p>
 */
@Testcontainers(disabledWithoutDocker = true)
class RedisInfraIntegrationTest {

    private static final String VERSION_KEY = "kb:cache:version";
    private static final String LIMIT_KEY_PREFIX = "kb:ratelimit:";

    @Container
    static GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    private static LettuceConnectionFactory connectionFactory;
    private static StringRedisTemplate redisTemplate;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeAll
    static void startRedisClient() {
        connectionFactory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        connectionFactory.afterPropertiesSet();
        connectionFactory.start();
        redisTemplate = new StringRedisTemplate(connectionFactory);
        redisTemplate.afterPropertiesSet();
    }

    @AfterAll
    static void stopRedisClient() {
        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
    }

    @BeforeEach
    void resetRedis() {
        redisTemplate.execute((RedisCallback<Object>) connection -> {
            connection.serverCommands().flushDb();
            return null;
        });
    }

    // ---------------------------------------------------------------- QaCacheService

    @Test
    void putThenGet_roundTripsAnswerAndCitationThroughRealRedis() {
        QaCacheService cache = newCacheService();
        CachedAnswer answer = new CachedAnswer(false, "北京是中国的首都", List.of(
                new ChatCitation(1, 10L, 1L, "doc.md", 0, "第一节", "北京是中国的首都"),
                new ChatCitation(2, 20L, 2L, "other.pdf", 3, "第二节", "中国的首都是北京")));
        String question = "北京是中国的首都吗？";
        String history = "上一轮：你好";

        cache.put(question, history, 5, answer);
        CachedAnswer loaded = cache.get(question, history, 5);

        assertThat(loaded).isNotNull();
        assertThat(loaded.refused()).isFalse();
        assertThat(loaded.answer()).isEqualTo("北京是中国的首都");
        assertThat(loaded.citations()).hasSize(2);
        assertThat(loaded.citations().get(0).index()).isEqualTo(1);
        assertThat(loaded.citations().get(0).chunkId()).isEqualTo(10L);
        assertThat(loaded.citations().get(0).documentId()).isEqualTo(1L);
        assertThat(loaded.citations().get(0).documentName()).isEqualTo("doc.md");
        assertThat(loaded.citations().get(0).chunkIndex()).isEqualTo(0);
        assertThat(loaded.citations().get(0).heading()).isEqualTo("第一节");
        assertThat(loaded.citations().get(0).content()).isEqualTo("北京是中国的首都");
        assertThat(loaded.citations().get(1).index()).isEqualTo(2);
        assertThat(loaded.citations().get(1).chunkId()).isEqualTo(20L);
        assertThat(loaded.citations().get(1).documentId()).isEqualTo(2L);
        assertThat(loaded.citations().get(1).chunkIndex()).isEqualTo(3);
        assertThat(loaded.citations().get(1).heading()).isEqualTo("第二节");
        assertThat(loaded.citations().get(1).content()).isEqualTo("中国的首都是北京");
    }

    @Test
    void put_writesAnswerUnderVersionedKeyWithConfiguredTtl() {
        QaCacheService cache = newCacheService();
        String question = "TTL 测试问题";
        cache.put(question, "", 4, new CachedAnswer(false, "答案", List.of()));

        String version = currentVersion();
        assertThat(version).isEqualTo("0");
        String key = QaCacheService.answerKey(version, question, "", 4);
        assertThat(key).startsWith("kb:answer:0:").hasSize("kb:answer:0:".length() + 64);
        assertThat(redisTemplate.hasKey(key)).isTrue();
        Long ttl = redisTemplate.getExpire(key, TimeUnit.SECONDS);
        assertThat(ttl).isNotNull().isBetween(3500L, 3600L);
    }

    @Test
    void put_refusedAnswer_usesNegativeTtl() {
        QaCacheService cache = newCacheService();
        String question = "知识库中没有的问题";
        cache.put(question, "", 4, new CachedAnswer(true, "抱歉，知识库中没有找到相关内容。", List.of()));

        String key = QaCacheService.answerKey(currentVersion(), question, "", 4);
        Long ttl = redisTemplate.getExpire(key, TimeUnit.SECONDS);
        assertThat(ttl).isNotNull().isBetween(1L, 60L);
        CachedAnswer loaded = cache.get(question, "", 4);
        assertThat(loaded).isNotNull();
        assertThat(loaded.refused()).isTrue();
        assertThat(loaded.citations()).isEmpty();
    }

    @Test
    void get_missesWhenQuestionHistoryOrTopKDiffers() {
        QaCacheService cache = newCacheService();
        cache.put("问题A", "历史1", 5, new CachedAnswer(false, "答案A", List.of()));

        assertThat(cache.get("问题A", "历史1", 5)).isNotNull();
        assertThat(cache.get("问题A", "历史2", 5)).isNull();
        assertThat(cache.get("问题B", "历史1", 5)).isNull();
        assertThat(cache.get("问题A", "历史1", 3)).isNull();
    }

    @Test
    void bumpVersion_incrementsCounterAndInvalidatesOldAnswers() {
        QaCacheService cache = newCacheService();
        assertThat(currentVersion()).isEqualTo("0");
        String question = "会过期的答案";
        cache.put(question, "", 5, new CachedAnswer(false, "旧答案", List.of()));
        assertThat(cache.get(question, "", 5)).isNotNull();

        cache.bumpVersion();

        String version = currentVersion();
        assertThat(version).isEqualTo("1");
        assertThat(cache.get(question, "", 5)).isNull();
        assertThat(redisTemplate.hasKey(QaCacheService.answerKey("0", question, "", 5))).isTrue();

        cache.put(question, "", 5, new CachedAnswer(false, "新答案", List.of()));
        CachedAnswer loaded = cache.get(question, "", 5);
        assertThat(loaded).isNotNull();
        assertThat(loaded.answer()).isEqualTo("新答案");
    }

    @Test
    void get_corruptedJson_returnsNullInsteadOfThrowing() {
        QaCacheService cache = newCacheService();
        String question = "坏数据问题";
        redisTemplate.opsForValue().set(QaCacheService.answerKey("0", question, "", 5), "{not-json");

        assertThat(cache.get(question, "", 5)).isNull();
    }

    // ------------------------------------------------- RedisSlidingWindowRateLimiter

    @Test
    void luaLimiter_allowsUpToLimitThenRejectsWithRetryAfter() {
        Clock clock = Clock.fixed(Instant.ofEpochMilli(10_000), ZoneOffset.UTC);
        RedisSlidingWindowRateLimiter limiter = newLimiter(clock, new SlidingWindowRateLimiter(clock));
        String key = uniqueKey("chat:10.0.0.1");

        assertThat(limiter.tryAcquire(key, 2, Duration.ofSeconds(60))).isTrue();
        assertThat(limiter.tryAcquire(key, 2, Duration.ofSeconds(60))).isTrue();

        RateLimitDecision rejected = limiter.tryAcquireWithRetryAfter(key, 2, Duration.ofSeconds(60));
        assertThat(rejected.allowed()).isFalse();
        assertThat(rejected.retryAfterSeconds()).isBetween(1L, 60L);

        // 真实 Redis 中应为一个 ZSET：2 个窗口内成员，带 PEXPIRE 过期时间
        assertThat(redisTemplate.opsForZSet().zCard(LIMIT_KEY_PREFIX + key)).isEqualTo(2L);
        assertThat(redisTemplate.getExpire(LIMIT_KEY_PREFIX + key, TimeUnit.SECONDS)).isBetween(1L, 60L);
        // 被拒绝时不再写入新成员
        assertThat(redisTemplate.opsForZSet().zCard(LIMIT_KEY_PREFIX + key)).isEqualTo(2L);
    }

    @Test
    void luaLimiter_retryAfterMatchesOldestEntryInWindow() {
        long now = 10_000L;
        long windowMillis = 30_000L;
        Clock clock = Clock.fixed(Instant.ofEpochMilli(now), ZoneOffset.UTC);
        RedisSlidingWindowRateLimiter limiter = newLimiter(clock, new SlidingWindowRateLimiter(clock));
        String key = uniqueKey("chat:10.0.0.2");

        assertThat(limiter.tryAcquire(key, 1, Duration.ofMillis(windowMillis))).isTrue();
        RateLimitDecision rejected = limiter.tryAcquireWithRetryAfter(key, 1, Duration.ofMillis(windowMillis));

        assertThat(rejected.allowed()).isFalse();
        // 最早成员在 now，窗口 30s：需等待 30s
        assertThat(rejected.retryAfterSeconds()).isEqualTo(30L);
    }

    @Test
    void luaLimiter_slidingWindowEvictsExpiredEntries() {
        long windowMillis = 10_000L;
        Clock early = Clock.fixed(Instant.ofEpochMilli(100_000), ZoneOffset.UTC);
        Clock late = Clock.fixed(Instant.ofEpochMilli(100_000 + windowMillis + 1), ZoneOffset.UTC);
        SlidingWindowRateLimiter fallback = new SlidingWindowRateLimiter(early);
        RedisSlidingWindowRateLimiter earlyLimiter = newLimiter(early, fallback);
        RedisSlidingWindowRateLimiter lateLimiter = newLimiter(late, fallback);
        String key = uniqueKey("chat:10.0.0.3");

        assertThat(earlyLimiter.tryAcquire(key, 1, Duration.ofMillis(windowMillis))).isTrue();
        assertThat(earlyLimiter.tryAcquire(key, 1, Duration.ofMillis(windowMillis))).isFalse();
        // 窗口滑过后，旧成员被 ZREMRANGEBYSCORE 清理，重新放行
        assertThat(lateLimiter.tryAcquire(key, 1, Duration.ofMillis(windowMillis))).isTrue();
        assertThat(redisTemplate.opsForZSet().zCard(LIMIT_KEY_PREFIX + key)).isEqualTo(1L);
    }

    @Test
    void luaLimiter_differentKeysHaveIndependentWindows() {
        Clock clock = Clock.fixed(Instant.ofEpochMilli(50_000), ZoneOffset.UTC);
        RedisSlidingWindowRateLimiter limiter = newLimiter(clock, new SlidingWindowRateLimiter(clock));
        String ip1 = uniqueKey("chat:10.0.0.4");
        String ip2 = uniqueKey("chat:10.0.0.5");

        assertThat(limiter.tryAcquire(ip1, 1, Duration.ofSeconds(60))).isTrue();
        assertThat(limiter.tryAcquire(ip1, 1, Duration.ofSeconds(60))).isFalse();
        assertThat(limiter.tryAcquire(ip2, 1, Duration.ofSeconds(60))).isTrue();
    }

    // ---------------------------------------------------------------- helpers

    private QaCacheService newCacheService() {
        return new QaCacheService(redisTemplate, objectMapper, new CacheProperties());
    }

    private RedisSlidingWindowRateLimiter newLimiter(Clock clock, SlidingWindowRateLimiter fallback) {
        return new RedisSlidingWindowRateLimiter(redisTemplate, fallback, clock);
    }

    private String currentVersion() {
        String value = redisTemplate.opsForValue().get(VERSION_KEY);
        return value == null || value.isBlank() ? "0" : value.trim();
    }

    private static String uniqueKey(String prefix) {
        return prefix + ":" + UUID.randomUUID();
    }
}
