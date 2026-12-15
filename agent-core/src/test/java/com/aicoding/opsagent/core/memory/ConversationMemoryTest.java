package com.aicoding.opsagent.core.memory;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ConversationMemoryTest {

    @Test
    void keepsOnlyLatestMaxTurns() {
        ConversationMemory memory = new ConversationMemory(2);
        memory.append("c1", "q1", "a1");
        memory.append("c1", "q2", "a2");
        memory.append("c1", "q3", "a3");

        List<ConversationMemory.Turn> history = memory.history("c1");

        assertThat(history).hasSize(2);
        assertThat(history.get(0).question()).isEqualTo("q3");
        assertThat(history.get(1).question()).isEqualTo("q2");
    }

    @Test
    void blankConversationIdIsNotStored() {
        ConversationMemory memory = new ConversationMemory(3);
        memory.append(" ", "q", "a");
        assertThat(memory.history(" ")).isEmpty();
    }

    @Test
    void longAnswerIsAbbreviatedAndClearRemovesHistory() {
        ConversationMemory memory = new ConversationMemory(3);
        memory.append("c1", "短链报错", "Redis 超时".repeat(100));

        String rendered = memory.render("c1");

        assertThat(rendered).contains("历史对话").contains("短链报错").contains("…");
        memory.clear("c1");
        assertThat(memory.render("c1")).isEmpty();
    }
}
