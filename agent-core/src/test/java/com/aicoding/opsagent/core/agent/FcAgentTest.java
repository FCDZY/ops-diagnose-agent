package com.aicoding.opsagent.core.agent;

import com.aicoding.opsagent.core.dto.DiagnoseResponse;
import com.aicoding.opsagent.core.memory.ConversationMemory;
import com.aicoding.opsagent.core.agent.exception.AgentTimeoutException;
import com.aicoding.opsagent.core.config.OpsAgentProperties;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingManager;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import reactor.core.publisher.Flux;

import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Function Calling 引擎单元测试：用脚本化的假 ChatModel 替代真实大模型 API。
 * 假模型按脚本依次返回 AssistantMessage —— 要么携带 tool_calls（发起工具调用），
 * 要么只有文本（最终报告）。测试不花钱、不依赖网络，还能精确控制每一轮模型返回什么。
 */
class FcAgentTest {

    private static OpsAgentProperties props(int maxSteps) {
        return new OpsAgentProperties(maxSteps, Duration.ofSeconds(60),
                new OpsAgentProperties.Retry(2, Duration.ofMillis(1), Duration.ofMillis(5)),
                new OpsAgentProperties.Context(12000, 8),
                new OpsAgentProperties.Executor(4, 8, 32));
    }

    /** 真实 ToolCallingManager（工具回调来自 Prompt 的 toolCallbacks，不依赖 Spring 容器） */
    private static ToolCallingManager toolCallingManager() {
        return DefaultToolCallingManager.builder().build();
    }

    /** 假模型也需要提供支持工具调用的默认 options（FcAgent 会在其基础上 mutate） */
    private static ChatOptions toolCapableOptions() {
        return ToolCallingChatOptions.builder().build();
    }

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

    /** 按脚本依次返回预置消息的假模型（同步与流式共用同一份脚本） */
    private static final class ScriptedChatModel implements ChatModel {

        private final Deque<AssistantMessage> replies = new ArrayDeque<>();

        ScriptedChatModel(AssistantMessage... replies) {
            this.replies.addAll(List.of(replies));
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            AssistantMessage message = replies.isEmpty()
                    ? new AssistantMessage("默认结论")
                    : replies.poll();
            return new ChatResponse(List.of(new Generation(message)));
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            return Flux.just(call(prompt));
        }

        @Override
        public ChatOptions getOptions() {
            return toolCapableOptions();
        }
    }

    /** 构造一条"模型请求调用工具"的 AssistantMessage */
    private static AssistantMessage toolCallReply(String toolName, String arguments) {
        AssistantMessage.ToolCall call = new AssistantMessage.ToolCall(
                "call-1", "function", toolName, arguments);
        return AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(call))
                .build();
    }

    @Test
    void callsToolThenProducesFinalAnswer() {
        ScriptedChatModel model = new ScriptedChatModel(
                toolCallReply("search_logs", "{\"serviceName\":\"shortlink-service\"}"),
                new AssistantMessage("## 根因\nRedis 命令超时"));
        ToolRegistry registry = new ToolRegistry(List.of(fakeTool("search_logs", "观测：ERROR Redis timeout")));
        ConversationMemory memory = new ConversationMemory(5);
        FcAgent agent = new FcAgent(model, toolCallingManager(), registry, memory, props(6));

        DiagnoseResponse response = agent.diagnose("conv-1", "短链接服务最近报什么错");

        assertThat(response.status()).isEqualTo("FINISHED");
        assertThat(response.engine()).isEqualTo("fc");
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
                toolCallReply("search_logs", "{}"),
                new AssistantMessage("根因是 Redis 超时"));
        ToolRegistry registry = new ToolRegistry(List.of(fakeTool("search_logs", "观测")));
        FcAgent agent = new FcAgent(model, toolCallingManager(), registry, new ConversationMemory(5), props(1));

        DiagnoseResponse response = agent.diagnose("conv-2", "短链报错");

        assertThat(response.status()).isEqualTo("MAX_STEPS_REACHED");
        assertThat(response.answer()).isEqualTo("根因是 Redis 超时");
        assertThat(response.trace()).hasSize(2);
        assertThat(response.steps()).isEqualTo(2);
    }

    @Test
    void unknownToolIsReportedAsFailedObservation() {
        ScriptedChatModel model = new ScriptedChatModel(
                toolCallReply("nope", "{}"),
                new AssistantMessage("结论"));
        ToolRegistry registry = new ToolRegistry(List.of(fakeTool("search_logs", "观测")));
        FcAgent agent = new FcAgent(model, toolCallingManager(), registry, new ConversationMemory(5), props(6));

        DiagnoseResponse response = agent.diagnose("conv-3", "短链报错");

        assertThat(response.trace().get(0).action()).isEqualTo("nope");
        assertThat(response.trace().get(0).toolSuccess()).isFalse();
        assertThat(response.trace().get(0).observation()).contains("不存在名为 nope");
        assertThat(response.toolInvocations()).hasSize(1);
        assertThat(response.toolInvocations().get(0).success()).isFalse();
    }

    @Test
    void retriesTransientModelFailure() {
        AtomicInteger calls = new AtomicInteger();
        ChatModel model = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                if (calls.getAndIncrement() == 0) {
                    throw new RuntimeException(new SocketTimeoutException("timeout"));
                }
                return new ChatResponse(List.of(new Generation(new AssistantMessage("重试成功后的报告"))));
            }

            @Override
            public Flux<ChatResponse> stream(Prompt prompt) {
                return Flux.error(new UnsupportedOperationException());
            }

            @Override
            public ChatOptions getOptions() {
                return toolCapableOptions();
            }
        };
        ToolRegistry registry = new ToolRegistry(List.of(fakeTool("search_logs", "观测")));
        FcAgent agent = new FcAgent(model, toolCallingManager(), registry, new ConversationMemory(5), props(6));

        DiagnoseResponse response = agent.diagnose("conv-4", "短链报错");

        assertThat(response.status()).isEqualTo("FINISHED");
        assertThat(response.answer()).contains("重试成功");
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void throwsTimeoutWhenTotalDeadlineExceeded() {
        ChatModel slowModel = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return new ChatResponse(List.of(new Generation(new AssistantMessage("太晚了"))));
            }

            @Override
            public Flux<ChatResponse> stream(Prompt prompt) {
                return Flux.just(call(prompt));
            }

            @Override
            public ChatOptions getOptions() {
                return toolCapableOptions();
            }
        };
        OpsAgentProperties shortTimeout = new OpsAgentProperties(6, Duration.ofMillis(30),
                new OpsAgentProperties.Retry(2, Duration.ofMillis(1), Duration.ofMillis(5)),
                new OpsAgentProperties.Context(12000, 8),
                new OpsAgentProperties.Executor(4, 8, 32));
        ToolRegistry registry = new ToolRegistry(List.of(fakeTool("search_logs", "观测")));
        FcAgent agent = new FcAgent(slowModel, toolCallingManager(), registry, new ConversationMemory(5), shortTimeout);

        assertThatThrownBy(() -> agent.diagnose("conv-5", "短链报错"))
                .isInstanceOf(AgentTimeoutException.class);
    }
}
