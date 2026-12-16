package com.aicoding.opsagent.core.agent.exception;

import java.time.Duration;

/** 单次诊断超过总超时 */
public class AgentTimeoutException extends AgentException {
    public AgentTimeoutException(long elapsedMs, Duration totalTimeout) {
        super("诊断超时：已运行 " + elapsedMs + "ms，超过总超时 " + totalTimeout.toMillis() + "ms");
    }
}
