package com.aicoding.opsagent.core.agent.context;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;

import java.util.List;

/**
 * 上下文 token 粗估器。
 *
 * <p>注意：{@link ToolResponseMessage#getText()} 是空串，assistant 的 tool_calls
 * 也不在 getText() 里；这两部分往往最占 token，必须单独算，否则会系统性低估。
 */
public final class TokenEstimator {

    private TokenEstimator() {
    }

    public static int estimate(Message message) {
        if (message == null) {
            return 0;
        }
        int total = estimate(message.getText());
        if (message instanceof AssistantMessage assistant) {
            for (AssistantMessage.ToolCall toolCall : assistant.getToolCalls()) {
                total += estimate(toolCall.name());
                total += estimate(toolCall.arguments());
            }
        } else if (message instanceof ToolResponseMessage toolResponse) {
            for (ToolResponseMessage.ToolResponse response : toolResponse.getResponses()) {
                total += estimate(response.name());
                total += estimate(response.responseData());
            }
        }
        return total;
    }

    // 粗估：中文约 1 token/字，英文约 1 token/4 字符。精确方案可引入 jtokkit/tiktoken。
    public static int estimate(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int cjk = 0;
        int other = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) {
                cjk++;
            } else {
                other++;
            }
        }
        return cjk + (other == 0 ? 0 : Math.max(1, other / 4));
    }

    public static int estimate(List<Message> messages) {
        return messages == null ? 0 : messages.stream().mapToInt(TokenEstimator::estimate).sum();
    }
}
