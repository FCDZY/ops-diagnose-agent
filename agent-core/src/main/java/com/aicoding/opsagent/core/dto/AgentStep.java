package com.aicoding.opsagent.core.dto;

/**
 * 智能体的一步推理轨迹（对外返回，方便前端把"智能体是怎么工作的"画出来）。
 *
 * <p>把推理过程返回给调用方，是这个项目在演示上的核心卖点：
 * 运维场景里"结论"必须可解释、可审计，如果只返回一份报告，
 * 用户没法判断这个结论是查出来的还是模型编的。
 * 有了轨迹，每一步用了什么工具、工具返回了什么，全都摆在明面上。
 *
 * @param step        第几轮
 * @param thought     模型这一轮的文本内容（Function Calling 下通常为 null 或简短说明）
 * @param action      调用的工具名，最后一轮给结论时为 null
 * @param actionInput 工具入参（原始 JSON 字符串）
 * @param observation 工具的观测结果，注意可能很长，前端可折叠展示
 * @param llmMs       本轮大模型调用耗时（毫秒）
 * @param toolMs      本轮工具执行耗时（毫秒）；未调用工具时为 0
 * @param toolSuccess 本轮工具是否成功；未调用工具时视为 true
 */
public record AgentStep(
        int step,
        String thought,
        String action,
        String actionInput,
        String observation,
        long llmMs,
        long toolMs,
        boolean toolSuccess
) {
}
