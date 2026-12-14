package com.zhiyuan.kb.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 缓存条件装配测试：app.redis.enabled 缺省/false 时只注册 NoOpAnswerCache；true 时只注册
 * QaCacheService，验证两个 AnswerCache bean 条件互斥、无歧义。
 */
class CacheConfigTest {

    private final ApplicationContextRunner baseRunner = new ApplicationContextRunner()
            .withUserConfiguration(CacheConfig.class);

    @Test
    void defaultPropertiesRegisterNoOpCache() {
        baseRunner.run(context -> {
            assertThat(context).hasSingleBean(AnswerCache.class);
            assertThat(context.getBean(AnswerCache.class)).isInstanceOf(NoOpAnswerCache.class);
            assertThat(context).doesNotHaveBean(QaCacheService.class);
            assertThat(context).hasSingleBean(CacheProperties.class);
        });
    }

    @Test
    void explicitFalseRegistersNoOpCache() {
        baseRunner.withPropertyValues("app.redis.enabled=false")
                .run(context -> {
                    assertThat(context).hasSingleBean(AnswerCache.class);
                    assertThat(context.getBean(AnswerCache.class)).isInstanceOf(NoOpAnswerCache.class);
                });
    }

    @Test
    void noOpCacheNeverStoresAnything() {
        baseRunner.run(context -> {
            AnswerCache cache = context.getBean(AnswerCache.class);
            CachedAnswer answer = new CachedAnswer(false, "答案", java.util.List.of());
            cache.put("问题", "历史", 5, answer);
            cache.bumpVersion();
            assertThat(cache.get("问题", "历史", 5)).isNull();
        });
    }

    @Test
    void enabledRegistersQaCacheServiceAndNotNoOp() {
        baseRunner.withUserConfiguration(QaCacheService.class)
                .withBean(StringRedisTemplate.class, () -> mock(StringRedisTemplate.class))
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withPropertyValues("app.redis.enabled=true")
                .run(context -> {
                    assertThat(context).hasSingleBean(AnswerCache.class);
                    assertThat(context.getBean(AnswerCache.class)).isInstanceOf(QaCacheService.class);
                    assertThat(context).doesNotHaveBean(NoOpAnswerCache.class);
                });
    }

    @Test
    void enabledDoesNotRegisterQaCacheServiceWhenDisabled() {
        baseRunner.withUserConfiguration(QaCacheService.class)
                .withBean(StringRedisTemplate.class, () -> mock(StringRedisTemplate.class))
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .run(context -> {
                    assertThat(context).doesNotHaveBean(QaCacheService.class);
                    assertThat(context).hasSingleBean(AnswerCache.class);
                    assertThat(context.getBean(AnswerCache.class)).isInstanceOf(NoOpAnswerCache.class);
                });
    }
}
