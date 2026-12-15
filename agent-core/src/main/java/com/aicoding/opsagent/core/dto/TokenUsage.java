package com.aicoding.opsagent.core.dto;

import org.springframework.ai.chat.metadata.Usage;

/**
 * Token 用量统计：一次诊断里所有大模型调用的累计消耗。
 *
 * <p>为什么值得单独统计？Agent 一次诊断可能调用 4~6 轮大模型，
 * 每轮都消耗 token —— 不统计用量，就没法回答"跑一次诊断到底花了多少钱"。
 * 这里把 promptTokens / completionTokens 分开记：前者对应上下文成本，
 * 后者对应输出成本，也能解释为什么工具 Observation 要做截断。
 *
 * @param promptTokens     输入 token 数
 * @param completionTokens 输出 token 数
 * @param totalTokens      合计（由前两者相加，避免个别模型实现 total 为空）
 */
public record TokenUsage(int promptTokens, int completionTokens, int totalTokens) {

    /** 没有用量信息时的零值（例如模型流式响应没有返回 usage） */
    public static final TokenUsage ZERO = new TokenUsage(0, 0, 0);

    public TokenUsage plus(TokenUsage other) {
        if (other == null) {
            return this;
        }
        return new TokenUsage(promptTokens + other.promptTokens(),
                completionTokens + other.completionTokens(),
                totalTokens + other.totalTokens());
    }

    /** 从 Spring AI 的 Usage 转换，所有字段做空值保护 */
    public static TokenUsage from(Usage usage) {
        if (usage == null) {
            return ZERO;
        }
        int prompt = usage.getPromptTokens() == null ? 0 : usage.getPromptTokens();
        int completion = usage.getCompletionTokens() == null ? 0 : usage.getCompletionTokens();
        return new TokenUsage(prompt, completion, prompt + completion);
    }
}
