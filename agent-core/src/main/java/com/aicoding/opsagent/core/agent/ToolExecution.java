package com.aicoding.opsagent.core.agent;

/**
 * 工具执行的内部结果：观测文本 + 耗时 + 成败。
 *
 * <p>对外的结构化统计见 {@link com.aicoding.opsagent.core.dto.ToolInvocation}。
 *
 * @param observation 工具返回的观测文本（失败时是一句"错误：..."）
 * @param costMs      工具执行耗时（毫秒）
 * @param success     工具是否执行成功
 */
public record ToolExecution(String observation, long costMs, boolean success) {
}
