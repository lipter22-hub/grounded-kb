package com.zhiyuan.kb.agent;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Agent 配置装配：开启 {@link AgentProperties} 的配置绑定（app.agent.*）。
 */
@Configuration
@EnableConfigurationProperties(AgentProperties.class)
public class AgentConfig {
}
