package com.zhiyuan.kb.agent;

/**
 * Agent 的一次工具调用记录（用于前端展示推理过程/排查问题）。
 *
 * @param step   执行序号（从 1 开始，按实际工具调用次数递增）
 * @param tool   工具名
 * @param input  工具入参（模型给出的 arguments JSON 字符串）
 * @param output 工具输出（截断到 app.agent.tool-output-max-chars 个字符，超长以 … 结尾）
 */
public record AgentStep(int step, String tool, String input, String output) {
}
