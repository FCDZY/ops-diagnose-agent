package com.aicoding.opsagent.core.agent;

import com.aicoding.opsagent.core.dto.AgentStep;
import com.aicoding.opsagent.core.dto.DiagnoseResponse;
import com.aicoding.opsagent.core.memory.ConversationMemory;
import com.aicoding.opsagent.core.agent.exception.AgentTimeoutException;
import com.aicoding.opsagent.core.config.OpsAgentProperties;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingManager;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.definition.ToolDefinition;
import reactor.core.publisher.Flux;

import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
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
        private final List<Prompt> prompts = new ArrayList<>();

        ScriptedChatModel(AssistantMessage... replies) {
            this.replies.addAll(List.of(replies));
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            prompts.add(prompt);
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

        // 降级后下一轮 Prompt 必须仍保留 System / User 历史，并追加 assistant(toolCalls) 与错误 Observation
        assertThat(model.prompts).hasSize(2);
        List<Message> secondRound = model.prompts.get(1).getInstructions();
        assertThat(secondRound).hasSize(4);
        assertThat(secondRound.get(0)).isInstanceOf(SystemMessage.class);
        assertThat(secondRound.get(1)).isInstanceOf(UserMessage.class);
        assertThat(((UserMessage) secondRound.get(1)).getText()).contains("短链报错");
        assertThat(secondRound.get(2)).isInstanceOf(AssistantMessage.class);
        assertThat(((AssistantMessage) secondRound.get(2)).getToolCalls()).hasSize(1);
        assertThat(secondRound.get(3)).isInstanceOf(ToolResponseMessage.class);
        ToolResponseMessage toolResponse = (ToolResponseMessage) secondRound.get(3);
        assertThat(toolResponse.getResponses()).hasSize(1);
        assertThat(toolResponse.getResponses().get(0).responseData()).contains("不存在名为 nope");
    }

    @Test
    void streamFallbackKeepsSystemAndUserMessages() {
        ScriptedChatModel model = new ScriptedChatModel(
                toolCallReply("nope", "{}"),
                new AssistantMessage("结论"));
        ToolRegistry registry = new ToolRegistry(List.of(fakeTool("search_logs", "观测")));
        FcAgent agent = new FcAgent(model, toolCallingManager(), registry, new ConversationMemory(5), props(6));
        AtomicReference<DiagnoseResponse> done = new AtomicReference<>();
        AgentEventSink sink = new AgentEventSink() {
            @Override
            public void onStart(String conversationId, List<String> toolNames) {
            }

            @Override
            public void onToken(String delta) {
            }

            @Override
            public void onStep(AgentStep step) {
            }

            @Override
            public void onDone(DiagnoseResponse response) {
                done.set(response);
            }

            @Override
            public void onError(String message) {
                throw new AssertionError("出现错误事件: " + message);
            }

            @Override
            public boolean isCancelled() {
                return false;
            }
        };

        agent.diagnoseStream("conv-stream", "短链报错", sink);

        assertThat(done.get()).isNotNull();
        assertThat(done.get().status()).isEqualTo("FINISHED");
        assertThat(model.prompts).hasSize(2);
        List<Message> secondRound = model.prompts.get(1).getInstructions();
        assertThat(secondRound).hasSize(4);
        assertThat(secondRound.get(0)).isInstanceOf(SystemMessage.class);
        assertThat(secondRound.get(1)).isInstanceOf(UserMessage.class);
        assertThat(((UserMessage) secondRound.get(1)).getText()).contains("短链报错");
        assertThat(secondRound.get(2)).isInstanceOf(AssistantMessage.class);
        assertThat(secondRound.get(3)).isInstanceOf(ToolResponseMessage.class);
        ToolResponseMessage toolResponse = (ToolResponseMessage) secondRound.get(3);
        assertThat(toolResponse.getResponses()).hasSize(1);
        assertThat(toolResponse.getResponses().get(0).responseData()).contains("不存在名为 nope");
    }

    @Test
    void managerFailureDoesNotReplayExecutedTools() {
        AtomicInteger executions = new AtomicInteger();
        OpsTool writeTool = new OpsTool() {
            @Override
            public String name() {
                return "write_tool";
            }

            @Override
            public String description() {
                return "测试写操作工具";
            }

            @Override
            public String inputExample() {
                return "{}";
            }

            @Override
            public String inputSchema() {
                return "{\"type\":\"object\",\"properties\":{}}";
            }

            @Override
            public String execute(String actionInput) {
                executions.incrementAndGet();
                return "已执行";
            }
        };
        ToolRegistry registry = new ToolRegistry(List.of(writeTool));
        ToolCallingManager failingManager = new ToolCallingManager() {
            @Override
            public List<ToolDefinition> resolveToolDefinitions(ToolCallingChatOptions options) {
                return List.of();
            }

            @Override
            public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse chatResponse) {
                // 模拟“执行了第一个工具后 manager 中途抛异常”
                registry.execute("write_tool", "{}");
                throw new IllegalStateException("模拟执行中途失败");
            }
        };
        ScriptedChatModel model = new ScriptedChatModel(
                toolCallReply("write_tool", "{}"),
                new AssistantMessage("结论"));
        FcAgent agent = new FcAgent(model, failingManager, registry, new ConversationMemory(5), props(6));

        DiagnoseResponse response = agent.diagnose("conv-fail", "短链报错");

        // manager 里已经执行过一次，降级路径不能再调用工具（否则写工具会被重复执行）
        assertThat(executions).hasValue(1);
        assertThat(response.status()).isEqualTo("FINISHED");
        assertThat(response.trace()).hasSize(2);
        assertThat(response.trace().get(0).toolSuccess()).isFalse();
        assertThat(response.trace().get(0).observation()).contains("工具执行器内部异常");
        assertThat(model.prompts).hasSize(2);
        List<Message> secondRound = model.prompts.get(1).getInstructions();
        assertThat(secondRound).hasSize(4);
        ToolResponseMessage toolResponse = (ToolResponseMessage) secondRound.get(3);
        assertThat(toolResponse.getResponses().get(0).responseData()).contains("工具执行器内部异常");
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
