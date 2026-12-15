package com.aicoding.opsagent.core.agent;

import com.aicoding.opsagent.core.dto.DiagnoseResponse;
import com.aicoding.opsagent.core.memory.ConversationMemory;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ReAct 循环单元测试：用脚本化的假 ChatModel 替代真实大模型 API，
 * 这样测试既不花钱、也不依赖网络，还能精确控制模型每一轮返回什么。
 */
class ReActAgentTest {

    private static OpsTool fakeTool(String name, String observation) {
        return new OpsTool() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String description() {
                return "测试工具 " + name;
            }

            @Override
            public String inputExample() {
                return "{\"serviceName\":\"shortlink-service\"}";
            }

            @Override
            public String inputSchema() {
                return "{\"type\":\"object\",\"properties\":{}}";
            }

            @Override
            public String execute(String actionInput) {
                return observation;
            }
        };
    }

    /** 按脚本依次返回预置文本的假模型 */
    private static final class ScriptedChatModel implements ChatModel {

        private final Deque<String> replies = new ArrayDeque<>();

        ScriptedChatModel(String... replies) {
            this.replies.addAll(List.of(replies));
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            String text = replies.isEmpty()
                    ? "{\"thought\":\"结束\",\"finalAnswer\":\"默认结论\"}"
                    : replies.poll();
            return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            return Flux.just(call(prompt));
        }
    }

    @Test
    void callsToolThenProducesFinalAnswer() {
        ScriptedChatModel model = new ScriptedChatModel(
                "{\"thought\":\"先查日志\",\"action\":\"search_logs\",\"actionInput\":{\"serviceName\":\"shortlink-service\"}}",
                "{\"thought\":\"信息够了\",\"action\":\"\",\"finalAnswer\":\"## 根因\\nRedis 命令超时\"}");
        ToolRegistry registry = new ToolRegistry(List.of(fakeTool("search_logs", "观测：ERROR Redis timeout")));
        ConversationMemory memory = new ConversationMemory(5);
        ReActAgent agent = new ReActAgent(model, registry, memory, new ObjectMapper(), 6);

        DiagnoseResponse response = agent.diagnose("conv-1", "短链接服务最近报什么错");

        assertThat(response.status()).isEqualTo("FINISHED");
        assertThat(response.engine()).isEqualTo("react");
        assertThat(response.steps()).isEqualTo(2);
        assertThat(response.answer()).contains("Redis 命令超时");
        assertThat(response.trace()).hasSize(2);
        assertThat(response.trace().get(0).action()).isEqualTo("search_logs");
        assertThat(response.trace().get(0).toolSuccess()).isTrue();
        assertThat(response.trace().get(0).llmMs()).isGreaterThanOrEqualTo(0);
        assertThat(response.trace().get(0).toolMs()).isGreaterThanOrEqualTo(0);
        assertThat(response.trace().get(1).action()).isNull();
        assertThat(response.toolInvocations()).hasSize(1);
        assertThat(response.toolInvocations().get(0).name()).isEqualTo("search_logs");
        assertThat(response.toolInvocations().get(0).success()).isTrue();
        assertThat(response.usage()).isNotNull();
        assertThat(memory.history("conv-1")).hasSize(1);
    }

    @Test
    void reachesMaxStepsAndForcesFinalAnswer() {
        ScriptedChatModel model = new ScriptedChatModel(
                "{\"thought\":\"查日志\",\"action\":\"search_logs\",\"actionInput\":{}}",
                "根因是 Redis 超时");
        ToolRegistry registry = new ToolRegistry(List.of(fakeTool("search_logs", "观测")));
        ReActAgent agent = new ReActAgent(model, registry, new ConversationMemory(5), new ObjectMapper(), 1);

        DiagnoseResponse response = agent.diagnose("conv-2", "短链报错");

        assertThat(response.status()).isEqualTo("MAX_STEPS_REACHED");
        assertThat(response.answer()).isEqualTo("根因是 Redis 超时");
        assertThat(response.trace()).hasSize(2);
        assertThat(response.steps()).isEqualTo(2);
    }

    @Test
    void malformedModelOutputBecomesFinalAnswer() {
        ScriptedChatModel model = new ScriptedChatModel("这不是 JSON");
        ToolRegistry registry = new ToolRegistry(List.of(fakeTool("search_logs", "观测")));
        ReActAgent agent = new ReActAgent(model, registry, new ConversationMemory(5), new ObjectMapper(), 6);

        DiagnoseResponse response = agent.diagnose("conv-3", "短链报错");

        assertThat(response.status()).isEqualTo("FINISHED");
        assertThat(response.answer()).isEqualTo("这不是 JSON");
        assertThat(response.trace()).hasSize(1);
        assertThat(response.trace().get(0).action()).isNull();
    }

    @Test
    void unknownToolIsReportedAsFailedObservation() {
        ScriptedChatModel model = new ScriptedChatModel(
                "{\"thought\":\"调不存在的工具\",\"action\":\"nope\",\"actionInput\":{}}",
                "{\"thought\":\"ok\",\"finalAnswer\":\"结论\"}");
        ToolRegistry registry = new ToolRegistry(List.of(fakeTool("search_logs", "观测")));
        ReActAgent agent = new ReActAgent(model, registry, new ConversationMemory(5), new ObjectMapper(), 6);

        DiagnoseResponse response = agent.diagnose("conv-4", "短链报错");

        assertThat(response.trace().get(0).action()).isEqualTo("nope");
        assertThat(response.trace().get(0).toolSuccess()).isFalse();
        assertThat(response.trace().get(0).observation()).contains("不存在名为 nope");
        assertThat(response.toolInvocations()).hasSize(1);
        assertThat(response.toolInvocations().get(0).success()).isFalse();
    }
}
