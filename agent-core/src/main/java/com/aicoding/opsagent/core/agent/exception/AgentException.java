package com.aicoding.opsagent.core.agent.exception;

/** Agent 运行时异常基类 */
public class AgentException extends RuntimeException {
    public AgentException(String message) {
        super(message);
    }

    public AgentException(String message, Throwable cause) {
        super(message, cause);
    }
}
