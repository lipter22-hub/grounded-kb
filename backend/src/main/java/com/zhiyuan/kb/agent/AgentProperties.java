package com.zhiyuan.kb.agent;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Agent 模式配置（app.agent.*）。
 */
@ConfigurationProperties(prefix = "app.agent")
public class AgentProperties {

    /** 是否启用 Agent 工具调用模式（关闭后 /api/agent/chat 不装配）。 */
    private boolean enabled = true;

    /** 最大推理轮数：每轮模型可以请求一次或多次工具调用；用完仍未收敛则兜底。 */
    private int maxSteps = 4;

    /** 记录到 steps[].output 的工具输出最大字符数（超长截断，避免响应过大）。 */
    private int toolOutputMaxChars = 300;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getMaxSteps() {
        return maxSteps;
    }

    public void setMaxSteps(int maxSteps) {
        this.maxSteps = maxSteps;
    }

    public int getToolOutputMaxChars() {
        return toolOutputMaxChars;
    }

    public void setToolOutputMaxChars(int toolOutputMaxChars) {
        this.toolOutputMaxChars = toolOutputMaxChars;
    }
}
