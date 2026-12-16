package com.aicoding.opsagent.core.agent.context;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ContextTrimmerTest {

    private static AssistantMessage toolCall(String args) {
        return AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("c1", "function", "search_logs", args)))
                .build();
    }

    private static ToolResponseMessage toolResponse(String data) {
        return ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse("c1", "search_logs", data)))
                .build();
    }

    @Test
    void keepsSystemAndFirstUserWhenOverBudget() {
        List<Message> history = new ArrayList<>();
        history.add(new SystemMessage("系统提示"));
        history.add(new UserMessage("第一个问题"));
        for (int i = 0; i < 5; i++) {
            history.add(toolCall("{\"limit\":10}"));
            history.add(toolResponse("结果".repeat(100)));
        }

        List<Message> trimmed = ContextTrimmer.trim(history, 300, 2);

        assertThat(trimmed.get(0)).isInstanceOf(SystemMessage.class);
        assertThat(trimmed.get(1)).isInstanceOf(UserMessage.class);
        assertThat(TokenEstimator.estimate(trimmed)).isLessThanOrEqualTo(300);
        assertThat(trimmed.size()).isLessThan(history.size());
    }

    @Test
    void keepsToolCallAndToolResponseTogether() {
        List<Message> history = new ArrayList<>();
        history.add(new SystemMessage("系统提示"));
        history.add(new UserMessage("问题"));
        for (int i = 0; i < 3; i++) {
            history.add(toolCall("{}"));
            history.add(toolResponse("观测".repeat(200)));
        }

        List<Message> trimmed = ContextTrimmer.trim(history, 250, 2);

        for (int i = 0; i < trimmed.size(); i++) {
            Message message = trimmed.get(i);
            if (message instanceof AssistantMessage assistant && assistant.hasToolCalls()) {
                assertThat(i + 1).isLessThan(trimmed.size());
                assertThat(trimmed.get(i + 1)).isInstanceOf(ToolResponseMessage.class);
            }
        }
    }

    @Test
    void returnsOriginalWhenWithinBudget() {
        List<Message> history = List.of(new SystemMessage("系统"), new UserMessage("问题"));

        assertThat(ContextTrimmer.trim(history, 1000, 8)).isSameAs(history);
    }

    @Test
    void estimatesToolContentNotJustText() {
        AssistantMessage message = toolCall("{\"query\":\"连接池\"}");

        assertThat(TokenEstimator.estimate(message)).isGreaterThan(0);
        assertThat(TokenEstimator.estimate("中文中文")).isEqualTo(4);
    }
}
