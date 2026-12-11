package com.zhiyuan.kb.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.aliyun.oss.OSS;
import com.aliyun.oss.OSSClientBuilder;
import com.zhiyuan.kb.common.exception.BusinessException;
import com.zhiyuan.kb.config.OssProperties;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/**
 * 真实阿里云 OSS 冒烟测试：验证 AK 有效、bucket 可读写、key 生成与异常映射。
 *
 * <p><b>默认不运行</b>（避免日常 mvn test 依赖网络和真实密钥），显式开启：</p>
 * <pre>
 * mvn test -Dtest=OssFileStorageSmokeTest -Doss.smoke=true
 * </pre>
 * <p>需要环境变量 {@code ALIYUN_OSS_ACCESS_KEY_ID} / {@code ALIYUN_OSS_ACCESS_KEY_SECRET}；
 * 可用 {@code -Doss.endpoint}、{@code -Doss.bucket} 覆盖默认值。</p>
 */
@EnabledIfSystemProperty(named = "oss.smoke", matches = "true")
class OssFileStorageSmokeTest {

    private static final String ENDPOINT =
            System.getProperty("oss.endpoint", "https://oss-cn-beijing.aliyuncs.com");
    private static final String BUCKET = System.getProperty("oss.bucket", "grounded-kb");
    private static final String KEY_PREFIX = "documents/smoke-";

    private static OSS ossClient;
    private static OssFileStorage storage;

    @BeforeAll
    static void setUp() {
        String accessKeyId = System.getenv("ALIYUN_OSS_ACCESS_KEY_ID");
        String accessKeySecret = System.getenv("ALIYUN_OSS_ACCESS_KEY_SECRET");
        assertThat(accessKeyId).as("环境变量 ALIYUN_OSS_ACCESS_KEY_ID").isNotBlank();
        assertThat(accessKeySecret).as("环境变量 ALIYUN_OSS_ACCESS_KEY_SECRET").isNotBlank();

        OssProperties properties = new OssProperties();
        properties.setEndpoint(ENDPOINT);
        properties.setBucket(BUCKET);
        properties.setAccessKeyId(accessKeyId);
        properties.setAccessKeySecret(accessKeySecret);
        properties.setKeyPrefix(KEY_PREFIX);

        ossClient = new OSSClientBuilder().build(ENDPOINT, accessKeyId, accessKeySecret);
        storage = new OssFileStorage(ossClient, properties);
    }

    @AfterAll
    static void tearDown() {
        if (ossClient != null) {
            ossClient.shutdown();
        }
    }

    @Test
    void store_read_delete_roundTrip() throws IOException {
        byte[] content = "# OSS 冒烟测试\n\n验证阿里云 OSS 读写与删除。".getBytes(StandardCharsets.UTF_8);

        String key = storage.store(new ByteArrayInputStream(content), "smoke.md", content.length, "text/markdown");
        assertThat(key).startsWith(KEY_PREFIX).endsWith(".md");

        try {
            try (InputStream in = storage.open(key)) {
                assertThat(in.readAllBytes()).isEqualTo(content);
            }
        } finally {
            storage.delete(key);
        }

        assertThatThrownBy(() -> storage.open(key))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getStatus().value()).isEqualTo(404));
    }

    @Test
    void delete_missingKey_isSilent() {
        storage.delete(KEY_PREFIX + "not-exists-" + System.nanoTime() + ".tmp");
    }
}
