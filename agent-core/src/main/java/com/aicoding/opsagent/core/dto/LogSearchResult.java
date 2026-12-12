package com.aicoding.opsagent.core.dto;

import java.util.List;

/**
 * 日志检索结果。
 *
 * <p>{@code tip} 字段是 log-service 为 Agent 准备的引导语（查不到日志时给下一步建议），
 * 它会作为 Observation 的一部分回灌给大模型，显著减少"用同样参数反复重试"的死循环。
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
