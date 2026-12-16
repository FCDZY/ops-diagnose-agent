package com.aicoding.opsagent.core.web.error;

import com.aicoding.opsagent.core.agent.exception.AgentBusyException;
import com.aicoding.opsagent.core.agent.exception.AgentException;
import com.aicoding.opsagent.core.agent.exception.AgentTimeoutException;
import com.aicoding.opsagent.core.agent.exception.ModelCallException;
import com.aicoding.opsagent.core.agent.retry.RetryPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.time.Instant;

/**
 * agent-core 全局异常处理：把内部异常映射成统一错误码 + HTTP 状态。
 *
 * <pre>
 * 429 RATE_LIMITED / MODEL_RATE_LIMITED  ← 任务队列满 / 模型限流（带 Retry-After）
 * 502 MODEL_CALL_FAILED                 ← 模型重试耗尽或不可重试
 * 502 UPSTREAM_ERROR                    ← 其他 Agent 异常
 * 504 AGENT_TIMEOUT                     ← 超过总超时
 * 500 INTERNAL_ERROR                    ← 兜底
 * </pre>
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(AgentBusyException.class)
    public ResponseEntity<ApiError> handleBusy(AgentBusyException e) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", "1")
                .body(new ApiError("RATE_LIMITED", e.getMessage(), traceId(), Instant.now()));
    }

    @ExceptionHandler(AgentTimeoutException.class)
    public ResponseEntity<ApiError> handleTimeout(AgentTimeoutException e) {
        return build(HttpStatus.GATEWAY_TIMEOUT, "AGENT_TIMEOUT", e.getMessage());
    }

    /**
     * 模型调用失败：限流单独返回 429（带 Retry-After），其余上游错误返回 502。
     */
    @ExceptionHandler(ModelCallException.class)
    public ResponseEntity<ApiError> handleModelCall(ModelCallException e) {
        if (RetryPolicy.isRateLimited(e)) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header("Retry-After", "1")
                    .body(new ApiError("MODEL_RATE_LIMITED", "模型服务限流，请稍后重试", traceId(), Instant.now()));
        }
        log.error("model call failed", e);
        return build(HttpStatus.BAD_GATEWAY, "MODEL_CALL_FAILED", "模型服务暂不可用，请稍后重试");
    }

    /** 其他 Agent 异常统一 502，调用方可以重试 */
    @ExceptionHandler(AgentException.class)
    public ResponseEntity<ApiError> handleAgent(AgentException e) {
        log.error("agent error", e);
        return build(HttpStatus.BAD_GATEWAY, "UPSTREAM_ERROR", e.getMessage());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> handleOther(Exception e) {
        log.error("unhandled error", e);
        return build(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "服务内部错误");
    }

    private ResponseEntity<ApiError> build(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status)
                .body(new ApiError(code, message, traceId(), Instant.now()));
    }

    private String traceId() {
        return MDC.get("traceId");
    }
}
