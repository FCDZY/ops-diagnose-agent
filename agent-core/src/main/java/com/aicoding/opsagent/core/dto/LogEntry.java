package com.aicoding.opsagent.core.dto;

/** 单条日志（与 log-service 的 LogEntry JSON 字段一一对应） */
public record LogEntry(
        String timestamp,
        String level,
        String serviceName,
        String thread,
        String logger,
        String traceId,
        String message
) {
}
