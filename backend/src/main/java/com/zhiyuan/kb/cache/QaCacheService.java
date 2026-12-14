package com.zhiyuan.kb.cache;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.chat.ChatCitation;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * 基于 Redis 的问答结果缓存实现（{@code app.redis.enabled=true} 时生效）。
 *
 * <p>键设计：</p>
 * <ul>
 *   <li>版本号：{@code kb:cache:version}（字符串自增）；</li>
 *   <li>答案键：{@code kb:answer:{version}:{sha256hex(question + "\n" + historyPrompt + "\n" + topK)}}。</li>
 * </ul>
 *
 * <p>版本号把「当前语料版本」编进 key：文档解析/删除/重解析后只需 {@code INCR} 版本号，
 * 旧版本条目自然过期，无需全量扫描删除。缓存是纯加速手段，任何 Redis 异常（连接失败、超时、
 * 反序列化失败）都只记 warn 并按未命中/跳过写入处理，<strong>绝不让聊天请求因缓存异常失败</strong>。</p>
 *
 * <p>命中/未命中指标由调用方 {@code ChatService} 统一记录，这里不重复计数。</p>
 */
@Service
@ConditionalOnProperty(name = "app.redis.enabled", havingValue = "true")
public class QaCacheService implements AnswerCache {

    private static final Logger log = LoggerFactory.getLogger(QaCacheService.class);

    /** 缓存版本号键。 */
    static final String VERSION_KEY = "kb:cache:version";

    /** 答案键前缀，完整 key 为 {@code kb:answer:{version}:{digest}}。 */
    static final String ANSWER_KEY_PREFIX = "kb:answer:";

    /** 版本号缺失时的默认版本（与 Redis INCR 从 0 开始的语义一致）。 */
    static final String DEFAULT_VERSION = "0";

    /** 配置异常（0 / 负数）时的兜底 TTL。 */
    private static final long DEFAULT_TTL_SECONDS = 3600;
    private static final long DEFAULT_NEGATIVE_TTL_SECONDS = 60;

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final CacheProperties properties;

    public QaCacheService(StringRedisTemplate redisTemplate,
                          ObjectMapper objectMapper,
                          CacheProperties properties) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    @Override
    public CachedAnswer get(String question, String historyPrompt, int topK) {
        try {
            String version = readVersion();
            String key = answerKey(version, question, historyPrompt, topK);
            String json = redisTemplate.opsForValue().get(key);
            if (json == null || json.isBlank()) {
                return null;
            }
            CachedAnswer cached = objectMapper.readValue(json, CachedAnswer.class);
            if (cached == null || cached.answer() == null || cached.answer().isBlank()) {
                // 结构不完整（例如旧版本/外部写入的脏数据）按未命中处理
                log.warn("问答缓存内容不完整，按未命中处理 key={}", key);
                return null;
            }
            List<ChatCitation> citations = cached.citations() == null ? List.of() : cached.citations();
            return new CachedAnswer(cached.refused(), cached.answer(), citations);
        } catch (JsonProcessingException e) {
            log.warn("问答缓存反序列化失败，按未命中处理: {}", e.getOriginalMessage());
            return null;
        } catch (RuntimeException e) {
            log.warn("读取问答缓存失败，降级为未命中: {}", e.getMessage());
            return null;
        }
    }

    @Override
    public void put(String question, String historyPrompt, int topK, CachedAnswer answer) {
        if (answer == null) {
            return;
        }
        try {
            String version = readVersion();
            String key = answerKey(version, question, historyPrompt, topK);
            String json = objectMapper.writeValueAsString(answer);
            redisTemplate.opsForValue().set(key, json, Duration.ofSeconds(ttlSecondsFor(answer)));
        } catch (JsonProcessingException e) {
            log.warn("问答缓存序列化失败，跳过写入: {}", e.getOriginalMessage());
        } catch (RuntimeException e) {
            log.warn("写入问答缓存失败，已忽略: {}", e.getMessage());
        }
    }

    @Override
    public void bumpVersion() {
        try {
            redisTemplate.opsForValue().increment(VERSION_KEY);
        } catch (RuntimeException e) {
            log.warn("递增问答缓存版本失败，已忽略: {}", e.getMessage());
        }
    }

    /** 读取当前缓存版本；版本键不存在时返回 {@code "0"}。Redis 异常向上抛出，由调用方降级处理。 */
    private String readVersion() {
        String version = redisTemplate.opsForValue().get(VERSION_KEY);
        if (version == null || version.isBlank()) {
            return DEFAULT_VERSION;
        }
        return version.trim();
    }

    /** 计算本次写入/读取使用的 TTL；拒答用负缓存 TTL，配置为 0 或负数时回落到默认值。 */
    long ttlSecondsFor(CachedAnswer answer) {
        long ttl = answer.refused() ? properties.getNegativeTtlSeconds() : properties.getTtlSeconds();
        if (ttl <= 0) {
            ttl = answer.refused() ? DEFAULT_NEGATIVE_TTL_SECONDS : DEFAULT_TTL_SECONDS;
        }
        return ttl;
    }

    /**
     * 生成答案键：{@code kb:answer:{version}:{sha256hex(question + "\n" + historyPrompt + "\n" + topK)}}。
     */
    static String answerKey(String version, String question, String historyPrompt, int topK) {
        return ANSWER_KEY_PREFIX + version + ":" + sha256Hex(hashInput(question, historyPrompt, topK));
    }

    /** 参与哈希的原像；null 问题/历史按空串处理，避免拼接出 "null" 与真实文本碰撞。 */
    static String hashInput(String question, String historyPrompt, int topK) {
        return (question == null ? "" : question)
                + "\n"
                + (historyPrompt == null ? "" : historyPrompt)
                + "\n"
                + topK;
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            // JDK 必须提供 SHA-256，正常不会走到这里
            throw new IllegalStateException("当前 JVM 不支持 SHA-256", e);
        }
    }
}
