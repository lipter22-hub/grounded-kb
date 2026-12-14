package com.zhiyuan.kb.agent.tools;

import java.util.Map;

/**
 * Agent 可调用工具的统一接口。
 *
 * <p>每个工具需要提供：名称、给模型看的描述、参数 JSON Schema（OpenAI function calling 的 parameters 格式），
 * 以及执行逻辑。工具实现类注册为 Spring Bean 后会被 {@code AgentService} 自动收集。</p>
 */
public interface AgentTool {

    /** 工具名（模型调用时使用，需全局唯一；如 knowledge_search / calculator / current_time）。 */
    String name();

    /** 工具描述（给模型看，说明什么时候用、返回什么）。 */
    String description();

    /**
     * 参数 JSON Schema（{@code {"type":"object","properties":{...},"required":[...]}}）。
     *
     * @return 参数 Schema
     */
    Map<String, Object> parametersSchema();

    /**
     * 执行工具。
     *
     * @param args 模型给出的参数（已解析为 Map；可能为空 Map，不会为 null）
     * @return 工具输出文本（字符串；knowledge_search 返回 JSON）
     * @throws RuntimeException 参数非法/执行失败时抛出，由调用方转成错误文本回传给模型
     */
    String execute(Map<String, Object> args);
}
