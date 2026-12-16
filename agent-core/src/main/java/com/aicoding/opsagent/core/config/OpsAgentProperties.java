package com.aicoding.opsagent.core.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Agent 运行参数（绑定 application.yml 的 ops-agent.agent.*）。
 *
 * <p>把分散的 @Value 收敛成一个可校验的配置对象：轮次、总超时、重试、上下文预算、线程池。
 * 每个嵌套 record 的紧凑构造器里给了默认值，配置缺省也不会变成 0 或 null。
 */
@ConfigurationProperties(prefix = "ops-agent.agent")
public record OpsAgentProperties(
        int maxSteps,
        Duration totalTimeout,
        Retry retry,
        Context context,
        Executor executor
) {
    public OpsAgentProperties {
        if (maxSteps <= 0) maxSteps = 6;
        if (totalTimeout == null) totalTimeout = Duration.ofSeconds(60);
        if (retry == null) retry = new Retry(3, Duration.ofMillis(500), Duration.ofSeconds(5));
        if (context == null) context = new Context(12000, 8);
        if (executor == null) executor = new Executor(4, 8, 32);
    }

    /** 模型调用重试：指数退避，退避等待也计入总超时 */
    public record Retry(int maxAttempts, Duration initialBackoff, Duration maxBackoff) {
        public Retry {
            if (maxAttempts <= 0) maxAttempts = 3;
            if (initialBackoff == null) initialBackoff = Duration.ofMillis(500);
            if (maxBackoff == null) maxBackoff = Duration.ofSeconds(5);
        }
    }

    /** 上下文预算：超过 maxTokens 时按"轮次单元"裁剪，保留最近 keepRecentMessages 条 */
    public record Context(int maxTokens, int keepRecentMessages) {
        public Context {
            if (maxTokens <= 0) maxTokens = 12000;
            if (keepRecentMessages <= 0) keepRecentMessages = 8;
        }
    }

    /** 诊断任务线程池：有界队列，满了直接拒绝 → 429 */
    public record Executor(int coreSize, int maxSize, int queueCapacity) {
        public Executor {
            if (coreSize <= 0) coreSize = 4;
            if (maxSize < coreSize) maxSize = Math.max(coreSize, 8);
            if (queueCapacity < 0) queueCapacity = 32;
        }
    }
}
