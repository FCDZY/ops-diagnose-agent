package com.aicoding.opsagent.log.dto;

import java.util.List;

/**
 * 日志检索结果。
 *
 * <p>为什么不直接返回 {@code List<LogEntry>}？因为对 Agent 来说，"元信息"和"日志本体"一样重要：
 * <ul>
 *   <li>windowStart/windowEnd：让模型明确"我这次查的到底是哪段时间"，
 *       避免它把上一次查询的结果当成这一次的（LLM 没有时间概念，必须显式喂给它）。</li>
 *   <li>total/tookMs：真实结果条数和"扫描耗时"，是运维诊断的证据链之一。</li>
 *   <li>tip：本次没有命中日志时的引导语。ReAct 智能体最怕的就是"工具返回空 → 模型继续用同样参数重试"，
 *       在返回值里直接给出下一步建议（放宽时间/去掉过滤条件）能显著减少无效循环。</li>
 * </ul>
 *
 * @param serviceName 实际查询的服务名
 * @param windowStart 实际查询窗口起点
 * @param windowEnd   实际查询窗口终点
 * @param tookMs      本次检索耗时（毫秒），真实场景下就是 ES 的 took
 * @param total       命中条数
 * @param tip         给调用方（Agent）的提示信息，正常命中时为 null
 * @param logs        日志列表，按时间倒序（最新的在最前面）
 */
public record LogSearchResult(
        String serviceName,
        String windowStart,
        String windowEnd,
        long tookMs,
        int total,
        String tip,
        List<LogEntry> logs
) {
}
