package com.zhiyuan.kb.storage;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 文件存储配置绑定：注册 {@link StorageProperties}，供 {@link LocalFileStorage} 使用。
 *
 * <p>两种实现的互斥由各自的条件注解保证：OSS 由 {@code app.oss.enabled} 控制，
 * 本地存储由 {@code app.storage.type=local} 控制（同时需 {@code OSS_ENABLED=false} 关闭 OSS）。</p>
 */
@Configuration
@EnableConfigurationProperties(StorageProperties.class)
public class StorageConfig {
}
