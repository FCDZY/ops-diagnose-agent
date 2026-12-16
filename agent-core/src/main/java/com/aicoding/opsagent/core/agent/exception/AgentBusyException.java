package com.aicoding.opsagent.core.agent.exception;

/** 诊断任务队列已满（线程池背压），映射为 HTTP 429 */
public class AgentBusyException extends AgentException {
    public AgentBusyException(String message) {
        super(message);
    }
}
