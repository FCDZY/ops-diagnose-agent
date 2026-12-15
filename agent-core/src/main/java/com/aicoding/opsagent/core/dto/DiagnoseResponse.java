package com.aicoding.opsagent.core.dto;

import java.util.List;

/**
 * 诊断响应。
 *
 * <p>注意它不止返回一份报告，而是返回了 <b>报告 + 完整推理轨迹</b>。
 * 这是本项目和"调一次大模型返回一段文本"最本质的区别，也是面试最好的展示点：
 * 用户能自己判断这个结论站不站得住脚 —— 每一步查了什么、查到了什么，全都在 trace 里。
 *
 * @param conversationId 会话 ID（回显，方便调用方下一次带上）
 * @param question       原始问题
 * @param engine         实际使用的诊断引擎（react / fc）
 * @param status         结束状态：FINISHED（模型自行收敛）/ MAX_STEPS_REACHED（轮次用尽后强制收敛）
 * @param answer         最终诊断报告（Markdown）
 * @param steps          实际执行的 ReAct 轮次
 * @param elapsedMs      总耗时（含所有大模型调用与工具远程调用的时间）
 * @param usage          大模型 token 用量统计
 * @param toolInvocations 每次工具调用的耗时与成败
 * @param trace          每一步的 Thought / Action / Observation
 * @param traceId        链路追踪 ID（与响应头 X-Trace-Id、各服务日志 MDC 里的 traceId 一致）
 */
public record DiagnoseResponse(
        String conversationId,
        String question,
        String engine,
        String status,
        String answer,
        int steps,
        long elapsedMs,
        TokenUsage usage,
        List<ToolInvocation> toolInvocations,
        List<ReActStep> trace,
        String traceId
) {
}
