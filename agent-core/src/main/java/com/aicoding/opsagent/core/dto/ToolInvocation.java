package com.aicoding.opsagent.core.dto;

/**
 * 一次工具调用的耗时与成败（时间统计用）。
 *
 * <p>轨迹 {@link AgentStep} 记录的是"每一步想了什么、查到了什么"，
 * 这里记录的是"花了多久、成没成" —— 两者配合，前端既能画推理时间线，
 * 也能把慢工具标红。
 *
 * @param name    工具名
 * @param costMs  工具执行耗时（毫秒）
 * @param success 是否成功（抛异常视为失败；工具正常返回文本视为成功）
 */
public record ToolInvocation(String name, long costMs, boolean success) {
}
