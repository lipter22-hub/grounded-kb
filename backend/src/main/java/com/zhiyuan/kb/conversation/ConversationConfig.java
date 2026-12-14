package com.zhiyuan.kb.conversation;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 多轮会话配置装配：开启 {@link ConversationProperties} 的配置绑定（app.conversation.*）。
 */
@Configuration
@EnableConfigurationProperties(ConversationProperties.class)
public class ConversationConfig {
}
