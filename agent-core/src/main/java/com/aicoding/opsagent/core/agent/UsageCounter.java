package com.aicoding.opsagent.core.agent;

import com.aicoding.opsagent.core.dto.TokenUsage;
import org.springframework.ai.chat.model.ChatResponse;

/**
 * 一次诊断内的 token 用量累加器。
 *
 * <p>同步调用时每次 ChatResponse 都带 usage，直接累加即可；
 * 流式调用时 usage 通常只在最后一个分片出现，由调用方沿途记录最后一个非零 usage 再 add()，
 * 避免把每个分片里的累计值重复相加。
 */
final class UsageCounter {

    private int promptTokens;
    private int completionTokens;

    void add(ChatResponse response) {
        if (response == null || response.getMetadata() == null) {
            return;
        }
        add(TokenUsage.from(response.getMetadata().getUsage()));
    }

    void add(TokenUsage usage) {
        if (usage == null) {
            return;
        }
        promptTokens += usage.promptTokens();
        completionTokens += usage.completionTokens();
    }

    TokenUsage toTokenUsage() {
        return new TokenUsage(promptTokens, completionTokens, promptTokens + completionTokens);
    }
}
