package com.aicoding.opsagent.core.web.error;

import java.time.Instant;

/** 统一错误响应体：code 为业务错误码，message 可读，traceId 用于串联日志 */
public record ApiError(String code, String message, String traceId, Instant timestamp) {
}
