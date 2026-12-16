package com.aicoding.opsagent.core.agent.exception;

/** 大模型调用失败（重试耗尽或不可重试） */
public class ModelCallException extends AgentException {
    public ModelCallException(String message, Throwable cause) {
        super(message, cause);
    }
}
