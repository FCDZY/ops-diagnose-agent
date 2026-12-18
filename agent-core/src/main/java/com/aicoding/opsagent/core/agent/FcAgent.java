package com.aicoding.opsagent.core.agent;

import com.aicoding.opsagent.core.dto.DiagnoseResponse;
import com.aicoding.opsagent.core.dto.AgentStep;
import com.aicoding.opsagent.core.dto.TokenUsage;
import com.aicoding.opsagent.core.dto.ToolInvocation;
import com.aicoding.opsagent.core.agent.context.ContextTrimmer;
import com.aicoding.opsagent.core.agent.exception.AgentException;
import com.aicoding.opsagent.core.agent.exception.AgentTimeoutException;
import com.aicoding.opsagent.core.agent.exception.ModelCallException;
import com.aicoding.opsagent.core.agent.retry.RetryPolicy;
import com.aicoding.opsagent.core.config.OpsAgentProperties;
import com.aicoding.opsagent.core.memory.ConversationMemory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.MessageAggregator;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 原生 Function Calling 智能体（项目的诊断引擎实现）。
 *
 * <h3>它是怎么工作的？</h3>
 * 把工具定义（JSON Schema）作为 OpenAI 的 {@code tools} 参数发给模型，模型返回结构化的
 * {@code tool_calls}（id/name/arguments）。工具执行与结果回灌（执行 tool_calls → 生成
 * ToolResponseMessage）交给 Spring AI 2.0 的 {@link ToolCallingManager}，我们保留外层轮次循环，
 * 这样才能记录每轮大模型耗时、每次工具调用耗时与成败，并把每一步轨迹记录成 {@link AgentStep} 返回前端。
 *
 * <h3>消息序列长什么样？</h3>
 * <pre>
 *   System(角色 + 报告格式要求)
 *   User(历史记忆 + 当前问题)
 *   while (轮次 &lt; maxSteps) {
 *       response = chatModel.call(Prompt(messages, toolsOptions))
 *       assistant = response.getResult().getOutput()
 *       if (assistant.getToolCalls().isEmpty()) return assistant.getText()   // 最终报告
 *       result = toolCallingManager.executeToolCalls(prompt, response)       // 执行工具 + 生成 tool 消息
 *       messages = result.conversationHistory()                             // 回灌下一轮
 *   }
 * </pre>
 */
@Component
public class FcAgent {

    private static final Logger log = LoggerFactory.getLogger(FcAgent.class);

    private static final String STATUS_FINISHED = "FINISHED";
    private static final String STATUS_MAX_STEPS = "MAX_STEPS_REACHED";

    /** 轮次用尽后的强制收尾指令 */
    private static final String MAX_STEPS_PROMPT =
            "已达到最大推理轮次限制。请立即基于上面所有工具返回的结果，直接输出 Markdown 格式的完整诊断报告，"
                    + "不要再调用任何工具。如果某些信息确实缺失，就在报告中如实说明“信息不足”，不要编造。";

    private static final String FINAL_STEP_OBSERVATION = "（Function Calling：模型直接输出诊断报告）";

    private final ChatModel chatModel;
    private final ToolCallingManager toolCallingManager;
    private final ToolRegistry toolRegistry;
    private final ConversationMemory conversationMemory;
    private final OpsAgentProperties properties;

    /** 最大轮次（大模型调用轮数上限） */
    private final int maxSteps;

    public FcAgent(ChatModel chatModel,
                   ToolCallingManager toolCallingManager,
                   ToolRegistry toolRegistry,
                   ConversationMemory conversationMemory,
                   OpsAgentProperties properties) {
        this.chatModel = chatModel;
        this.toolCallingManager = toolCallingManager;
        this.toolRegistry = toolRegistry;
        this.conversationMemory = conversationMemory;
        this.properties = properties;
        this.maxSteps = properties.maxSteps();
    }

    // ==================== 同步版 ====================

    /**
     * 执行一次完整的原生 Function Calling 诊断。
     *
     * @param conversationId 会话 ID，用于取历史记忆；为空表示单次对话
     * @param question       用户的自然语言提问
     */
    public DiagnoseResponse diagnose(String conversationId, String question) {
        long begin = System.currentTimeMillis();
        RunContext ctx = newRunContext(begin);
        List<AgentStep> trace = new ArrayList<>();
        List<ToolInvocation> toolInvocations = new ArrayList<>();
        UsageCounter usage = new UsageCounter();

        // ---------- 组装初始消息（历史记忆 + 当前问题）----------
        List<Message> messages = new ArrayList<>();
        messages.add(new SystemMessage(buildSystemPrompt()));
        messages.add(new UserMessage(buildUserMessage(conversationId, question)));

        // tools 选项：把工具定义随请求发给模型（工具执行交给 ToolCallingManager）
        ChatOptions toolsOptions = toolOptions();

        for (int step = 1; step <= maxSteps; step++) {
            checkDeadline(ctx);
            // 超过 token 预算时裁剪历史（按轮次单元，不拆散 tool_calls 与其响应）
            messages = ContextTrimmer.trim(messages, properties.context().maxTokens(),
                    properties.context().keepRecentMessages());
            log.info("===== FC 第 {}/{} 轮，开始调用大模型 =====", step, maxSteps);

            Prompt prompt = new Prompt(messages, toolsOptions);
            long llmBegin = System.nanoTime();
            ChatResponse response = callModel(prompt, usage, ctx);
            long llmMs = elapsedMs(llmBegin);
            checkDeadline(ctx);
            AssistantMessage assistant = response.getResult().getOutput();
            String text = assistant.getText();
            List<AssistantMessage.ToolCall> toolCalls = assistant.getToolCalls();

            // ---- 情况 1：模型没有发起工具调用 —— 它直接给出了最终报告，循环收敛 ----
            if (toolCalls == null || toolCalls.isEmpty()) {
                log.info("第 {} 轮 模型直接输出最终诊断报告，循环结束", step);
                String answer = text == null ? "" : text;
                trace.add(new AgentStep(step, null, null, null, FINAL_STEP_OBSERVATION, llmMs, 0L, true));
                conversationMemory.append(conversationId, question, answer);
                return buildResponse(conversationId, question, STATUS_FINISHED, answer, step, begin,
                        trace, usage, toolInvocations);
            }

            // ---- 情况 2：模型请求调用工具（一次可能多个）：协议细节交给 ToolCallingManager ----
            // 它负责执行每个 tool_call、按 id 生成 ToolResponseMessage，并返回新的消息历史。
            // 模型可能幻觉出未注册的工具名：此时先拦下，整批走手动路径（尚未执行任何工具，回放安全）。
            boolean allKnown = toolCalls.stream().allMatch(toolCall -> toolRegistry.contains(toolCall.name()));
            if (!allKnown) {
                messages = fallbackExecuteTools(step, text, llmMs, messages, assistant, toolCalls,
                        trace, toolInvocations, null);
                continue;
            }
            // 已经进入 ToolCallingManager 后，如果中途抛异常，其中可能已有工具执行过；
            // 不能整批重放（写工具会被重复执行），只把本轮 tool_calls 标记为失败 Observation 回灌，
            // 让模型下一轮自行决定重试或换工具。
            ToolExecutionResult result;
            ToolInvocationRecorder.start();
            try {
                result = toolCallingManager.executeToolCalls(prompt, response);
            } catch (RuntimeException e) {
                ToolInvocationRecorder.drain();
                log.warn("ToolCallingManager 执行失败，不再重放工具，返回错误观测: {}", e.getMessage());
                messages = failedToolResponses(step, text, llmMs, messages, assistant, toolCalls, e,
                        trace, toolInvocations, null);
                continue;
            }
            List<ToolInvocation> recorded = ToolInvocationRecorder.drain();
            Map<String, String> observations = observationsFromHistory(result.conversationHistory());

            for (int i = 0; i < toolCalls.size(); i++) {
                AssistantMessage.ToolCall toolCall = toolCalls.get(i);
                ToolInvocation invocation = i < recorded.size()
                        ? recorded.get(i) : new ToolInvocation(toolCall.name(), 0L, true);
                toolInvocations.add(invocation);
                trace.add(new AgentStep(step, text, toolCall.name(), toolCall.arguments(),
                        observations.getOrDefault(toolCall.id(), ""), llmMs,
                        invocation.costMs(), invocation.success()));
            }

            // 下一轮的消息历史由框架根据 tool_calls 与工具响应拼好
            messages = new ArrayList<>(result.conversationHistory());
        }

        // ---------- 轮次用尽仍未收敛：强制收尾，保证接口永远有结果返回 ----------
        log.warn("已达最大轮次 {}，强制模型给出结论", maxSteps);
        return forceFinalAnswer(conversationId, question, messages, trace, begin, null, usage, toolInvocations, ctx);
    }

    // ==================== 流式版 ====================

    /**
     * 流式版本（为网关的 SSE 接口服务）。
     *
     * <p>与同步版的区别：每一轮都通过 {@code chatModel.stream()} 拿增量，
     * 文本增量实时推给前端；{@link MessageAggregator} 负责把流式分片聚合成完整消息
     * （否则 tool_calls 的 arguments 在流里是一段一段的，没法直接执行）。
     * 循环逻辑与同步版一致。
     */
    public DiagnoseResponse diagnoseStream(String conversationId, String question, AgentEventSink sink) {
        long begin = System.currentTimeMillis();
        RunContext ctx = newRunContext(begin);
        List<AgentStep> trace = new ArrayList<>();
        List<ToolInvocation> toolInvocations = new ArrayList<>();
        UsageCounter usage = new UsageCounter();

        List<Message> messages = new ArrayList<>();
        messages.add(new SystemMessage(buildSystemPrompt()));
        messages.add(new UserMessage(buildUserMessage(conversationId, question)));
        ChatOptions toolsOptions = toolOptions();

        sink.onStart(conversationId, toolRegistry.names());

        try {
            for (int step = 1; step <= maxSteps; step++) {
                if (sink.isCancelled()) {
                    log.info("客户端已断开，Function Calling 流式循环提前结束（第 {} 轮）", step);
                    return null;
                }
                checkDeadline(ctx);
                messages = ContextTrimmer.trim(messages, properties.context().maxTokens(),
                        properties.context().keepRecentMessages());
                log.info("===== FC 流式 第 {}/{} 轮 =====", step, maxSteps);

                Prompt prompt = new Prompt(messages, toolsOptions);
                long llmBegin = System.nanoTime();
                ChatResponse full = streamModel(prompt, sink, usage, ctx);
                long llmMs = elapsedMs(llmBegin);
                checkDeadline(ctx);
                sink.onRound(step, llmMs);
                AssistantMessage assistant = full.getResult().getOutput();
                String text = assistant.getText();
                List<AssistantMessage.ToolCall> toolCalls = assistant.getToolCalls();

                // ---- 情况 1：模型直接给出最终报告 ----
                if (toolCalls == null || toolCalls.isEmpty()) {
                    String answer = text == null ? "" : text;
                    AgentStep stepRecord = new AgentStep(step, null, null, null, FINAL_STEP_OBSERVATION,
                            llmMs, 0L, true);
                    trace.add(stepRecord);
                    sink.onStep(stepRecord);
                    conversationMemory.append(conversationId, question, answer);
                    DiagnoseResponse response = buildResponse(conversationId, question, STATUS_FINISHED,
                            answer, step, begin, trace, usage, toolInvocations);
                    sink.onDone(response);
                    return response;
                }

                // ---- 情况 2：模型发起工具调用：执行与回灌交给 ToolCallingManager ----
                boolean allKnown = toolCalls.stream().allMatch(toolCall -> toolRegistry.contains(toolCall.name()));
                for (AssistantMessage.ToolCall toolCall : toolCalls) {
                    sink.onToolStart(step, toolCall.name(), toolCall.arguments());
                }
                if (!allKnown) {
                    // 未知名工具：尚未进入 manager、没有工具执行过，整批手动路径是安全的
                    messages = fallbackExecuteTools(step, text, llmMs, messages, assistant, toolCalls,
                            trace, toolInvocations, sink);
                    continue;
                }
                ToolExecutionResult result;
                ToolInvocationRecorder.start();
                try {
                    result = toolCallingManager.executeToolCalls(prompt, full);
                } catch (RuntimeException e) {
                    ToolInvocationRecorder.drain();
                    log.warn("ToolCallingManager 执行失败，不再重放工具，返回错误观测: {}", e.getMessage());
                    messages = failedToolResponses(step, text, llmMs, messages, assistant, toolCalls, e,
                            trace, toolInvocations, sink);
                    continue;
                }
                List<ToolInvocation> recorded = ToolInvocationRecorder.drain();
                Map<String, String> observations = observationsFromHistory(result.conversationHistory());
                for (int i = 0; i < toolCalls.size(); i++) {
                    AssistantMessage.ToolCall toolCall = toolCalls.get(i);
                    ToolInvocation invocation = i < recorded.size()
                            ? recorded.get(i) : new ToolInvocation(toolCall.name(), 0L, true);
                    toolInvocations.add(invocation);
                    sink.onToolEnd(step, invocation);
                    AgentStep stepRecord = new AgentStep(step, text, toolCall.name(),
                            toolCall.arguments(), observations.getOrDefault(toolCall.id(), ""),
                            llmMs, invocation.costMs(), invocation.success());
                    trace.add(stepRecord);
                    sink.onStep(stepRecord);
                }
                messages = new ArrayList<>(result.conversationHistory());
            }

            // ---- 轮次用尽：流式强制收尾 ----
            log.warn("已达最大轮次 {}，流式强制模型给出结论", maxSteps);
            return forceFinalAnswer(conversationId, question, messages, trace, begin, sink,
                    usage, toolInvocations, ctx);

        } catch (Exception e) {
            if (e instanceof CancellationException) {
                log.info("客户端断开连接，Function Calling 流式诊断结束");
                return null;
            }
            if (e instanceof AgentTimeoutException) {
                log.warn("流式诊断超时: {}", e.getMessage());
                if (!sink.isCancelled()) {
                    sink.onError("诊断超时：" + e.getMessage());
                }
                return null;
            }
            log.error("流式诊断失败", e);
            sink.onError("诊断执行失败：" + e.getClass().getSimpleName() + " - " + e.getMessage()
                    + "（常见原因：未配置 DEEPSEEK_API_KEY、网络不通、余额不足）");
            return null;
        }
    }

    /**
     * 流式调用一次大模型：文本增量实时推给前端，返回值的 assistant 是聚合后的完整消息
     * （包含完整的 tool_calls，供循环判断下一步）。
     *
     * <p>注意 {@link MessageAggregator#aggregate} 的用法：返回的 Flux 仍然是原来的分片流，
     * 只是多挂了回调；流结束时回调把聚合好的 {@link ChatResponse} 塞进 {@code aggregated}。
     */
    private ChatResponse streamAssistant(Prompt prompt, AgentEventSink sink,
                                        UsageCounter usage, RunContext ctx, AtomicBoolean emitted) {
        Flux<ChatResponse> flux = chatModel.stream(prompt);

        AtomicReference<ChatResponse> aggregated = new AtomicReference<>();
        Flux<ChatResponse> stream = new MessageAggregator().aggregate(flux, aggregated::set);
        TokenUsage lastUsage = TokenUsage.ZERO;

        for (ChatResponse chunk : stream.toIterable()) {
            if (sink.isCancelled()) {
                throw new CancellationException("客户端已断开，停止 Function Calling 流式输出");
            }
            checkDeadline(ctx);
            if (chunk == null || chunk.getResult() == null || chunk.getResult().getOutput() == null) {
                continue;
            }
            String delta = chunk.getResult().getOutput().getText();
            if (delta != null && !delta.isEmpty()) {
                sink.onToken(delta);
                emitted.set(true);
            }
            if (chunk.getMetadata() != null) {
                TokenUsage chunkUsage = TokenUsage.from(chunk.getMetadata().getUsage());
                if (chunkUsage.totalTokens() > 0) {
                    lastUsage = chunkUsage;
                }
            }
        }
        usage.add(lastUsage);

        ChatResponse full = aggregated.get();
        if (full == null || full.getResult() == null || full.getResult().getOutput() == null) {
            throw new IllegalStateException("大模型没有返回任何内容");
        }
        return full;
    }

    /**
     * 轮次用尽后的强制收尾：再问模型一次"基于已有工具结果直接给结论"。
     *
     * <p>注意这一次调用<b>不带 tools 选项</b>（Prompt 只有 messages），
     * 模型没有工具可调，只能输出文本报告。
     */
    private DiagnoseResponse forceFinalAnswer(String conversationId, String question,
                                              List<Message> messages, List<AgentStep> trace,
                                              long begin, AgentEventSink sink,
                                              UsageCounter usage, List<ToolInvocation> toolInvocations,
                                              RunContext ctx) {
        messages = ContextTrimmer.trim(messages, properties.context().maxTokens(),
                properties.context().keepRecentMessages());
        messages.add(new UserMessage(MAX_STEPS_PROMPT));
        checkDeadline(ctx);

        Prompt finalPrompt = new Prompt(messages, chatModel.getOptions());
        String answer;
        long llmBegin = System.nanoTime();
        if (sink == null) {
            ChatResponse response = callModel(finalPrompt, usage, ctx);
            answer = response.getResult().getOutput().getText();
        } else {
            ChatResponse full = streamModel(finalPrompt, sink, usage, ctx);
            answer = full.getResult().getOutput().getText();
        }
        long llmMs = elapsedMs(llmBegin);
        answer = answer == null ? "" : answer;

        // steps = 大模型调用轮数（循环次数），不是 trace 条数 ——
        // 一轮可能并行调多个工具，trace 条数会大于轮数。
        int finalRound = maxSteps + 1;
        AgentStep stepRecord = new AgentStep(finalRound, null, null, null,
                "（达到最大轮次，强制收敛）", llmMs, 0L, true);
        trace.add(stepRecord);
        if (sink != null) {
            sink.onStep(stepRecord);
        }
        conversationMemory.append(conversationId, question, answer);

        DiagnoseResponse response = buildResponse(conversationId, question, STATUS_MAX_STEPS,
                answer, finalRound, begin, trace, usage, toolInvocations);
        if (sink != null) {
            sink.onDone(response);
        }
        return response;
    }

    // ==================== 模型调用：超时 / 重试 / 流式 ====================

    /** 一次请求的运行上下文：请求开始时间 + 总超时截止点 */
    private record RunContext(long beginMillis, long deadlineNanos) {
    }

    private RunContext newRunContext(long beginMillis) {
        return new RunContext(beginMillis, System.nanoTime() + properties.totalTimeout().toNanos());
    }

    private void checkDeadline(RunContext ctx) {
        if (System.nanoTime() > ctx.deadlineNanos()) {
            throw new AgentTimeoutException(System.currentTimeMillis() - ctx.beginMillis(),
                    properties.totalTimeout());
        }
    }

    private void sleepBackoff(long backoffMs, RunContext ctx) {
        long remainingMs = (ctx.deadlineNanos() - System.nanoTime()) / 1_000_000;
        if (remainingMs <= 0) {
            throw new AgentTimeoutException(System.currentTimeMillis() - ctx.beginMillis(),
                    properties.totalTimeout());
        }
        try {
            Thread.sleep(Math.min(backoffMs, remainingMs));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AgentException("重试等待被中断", e);
        }
    }

    /** 同步调用模型：可重试异常按指数退避重试，耗尽或不可重试包装成 ModelCallException */
    private ChatResponse callModel(Prompt prompt, UsageCounter usage, RunContext ctx) {
        int maxAttempts = properties.retry().maxAttempts();
        long backoffMs = properties.retry().initialBackoff().toMillis();
        for (int attempt = 1; ; attempt++) {
            checkDeadline(ctx);
            try {
                ChatResponse response = chatModel.call(prompt);
                checkDeadline(ctx);
                usage.add(response);
                return response;
            } catch (AgentTimeoutException e) {
                throw e;
            } catch (RuntimeException e) {
                boolean canRetry = attempt < maxAttempts && RetryPolicy.isRetryable(e);
                if (!canRetry) {
                    throw new ModelCallException("模型调用失败（已尝试 " + attempt + " 次）：" + e.getMessage(), e);
                }
                log.warn("模型调用第 {} 次失败，{}ms 后重试: {}", attempt, backoffMs, e.getMessage());
                sleepBackoff(backoffMs, ctx);
                backoffMs = Math.min(backoffMs * 2, properties.retry().maxBackoff().toMillis());
            }
        }
    }

    /** 流式调用模型：只有在尚未吐出任何 token 时才重试，避免前端看到重复内容 */
    private ChatResponse streamModel(Prompt prompt, AgentEventSink sink,
                                     UsageCounter usage, RunContext ctx) {
        int maxAttempts = properties.retry().maxAttempts();
        long backoffMs = properties.retry().initialBackoff().toMillis();
        for (int attempt = 1; ; attempt++) {
            checkDeadline(ctx);
            AtomicBoolean emitted = new AtomicBoolean(false);
            try {
                return streamAssistant(prompt, sink, usage, ctx, emitted);
            } catch (CancellationException e) {
                throw e;
            } catch (AgentTimeoutException e) {
                throw e;
            } catch (RuntimeException e) {
                boolean canRetry = !emitted.get() && attempt < maxAttempts && RetryPolicy.isRetryable(e);
                if (!canRetry) {
                    throw new ModelCallException("模型流式调用失败（已尝试 " + attempt + " 次）：" + e.getMessage(), e);
                }
                log.warn("流式模型调用第 {} 次失败，{}ms 后重试: {}", attempt, backoffMs, e.getMessage());
                sleepBackoff(backoffMs, ctx);
                backoffMs = Math.min(backoffMs * 2, properties.retry().maxBackoff().toMillis());
            }
        }
    }

    // ==================== 工具与提示词 ====================

    /**
     * 原生 Function Calling 的选项。
     *
     * <p>以模型的默认 options 为基准（保住 application.yml 的 {@code spring.ai.openai.chat.*} 配置），
     * 只追加 {@code toolCallbacks}（工具定义 JSON Schema）。工具执行不再靠开关控制：
     * 外层调用 {@link ToolCallingManager} 手动执行，{@code ChatModel.call} 只负责返回原始响应。
     */
    private ChatOptions toolOptions() {
        ChatOptions.Builder<?> builder = chatModel.getOptions().mutate();
        if (builder instanceof ToolCallingChatOptions.Builder<?> toolBuilder) {
            return toolBuilder.toolCallbacks(toolRegistry.asToolCallbacks()).build();
        }
        throw new IllegalStateException("当前 ChatModel 不支持工具调用: " + chatModel.getClass().getName());
    }

    /**
     * 系统提示词 —— 原生 Function Calling 模式下，工具清单由 tools 协议字段自动注入，
     * 不需要写进提示词，提示词只保留角色、铁律和报告格式。
     */
    private String buildSystemPrompt() {
        return """
                你是一位资深的 SRE 运维诊断专家，正在使用原生 Function Calling（工具调用）模式排查线上故障。

                系统已经把可用工具以结构化方式提供给你，你可以直接调用工具获取事实证据。
                你的工作方式：思考需要什么信息 -> 调用工具 -> 阅读工具返回结果 -> 必要时继续调用工具 ->
                信息足够后直接输出最终诊断报告。

                # 铁律
                1. 不要臆造日志内容或知识文档内容，所有结论必须来自工具返回的结果。
                2. 如果日志里确实没有明显异常，就如实说明“未发现异常”，绝不编造故障。
                3. 最多执行 %d 轮，达到上限前必须输出最终报告。
                4. 推荐路径：先用 search_logs 看 ERROR 定位现象，再用 search_logs 看 WARN 找更早的线索，
                   然后针对现象用 search_knowledge 查标准处置方案，最后汇总成报告。

                # 最终诊断报告的格式要求（最终回答直接输出 Markdown，不要再调用工具）
                必须使用 Markdown，并包含以下小节：
                ## 一、故障现象
                ## 二、根因分析
                ## 三、证据链（引用具体的日志时间、线程和内容，以及引用的知识文档标题）
                ## 四、处理建议（分“立即止血”和“长期优化”两档）
                """.formatted(maxSteps);
    }

    /** 用户消息 = 历史记忆 + 当前问题 */
    private String buildUserMessage(String conversationId, String question) {
        String history = conversationMemory.render(conversationId);
        return (history.isEmpty() ? "" : history + "\n")
                + "【当前问题】\n" + question;
    }

    /** 从工具执行后的消息历史里提取每个 tool_call 的响应文本（key = tool_call id） */
    private Map<String, String> observationsFromHistory(List<Message> history) {
        Map<String, String> observations = new HashMap<>();
        for (Message message : history) {
            if (message instanceof ToolResponseMessage toolResponseMessage) {
                for (ToolResponseMessage.ToolResponse toolResponse : toolResponseMessage.getResponses()) {
                    observations.put(toolResponse.id(), toolResponse.responseData());
                }
            }
        }
        return observations;
    }

    /**
     * 手动执行工具调用并构造回灌消息：仅在模型给出未注册工具名时使用。
     * 此时 ToolCallingManager 还没有执行任何工具，整批逐个执行不会重放已生效的调用；
     * 注意：如果 manager 执行中途抛异常，应走 {@link #failedToolResponses}，绝不能回到这里重放整批工具
     * （否则已执行的写工具会被重复执行；当前 search_logs / search_knowledge 只读，但语义上不应依赖这一点）。
     * 未知工具由 ToolRegistry 返回可读的错误文本，模型下一轮可以据此自我修正。
     * 必须在已有消息历史（System / User / 之前轮次）之后追加 assistant(toolCalls) 与 ToolResponseMessage，
     * 否则下一轮模型会丢失系统提示词和用户问题。
     * 流式场景的 onToolStart 由调用方在进入本方法前发出。
     */
    private List<Message> fallbackExecuteTools(int step, String text, long llmMs,
                                               List<Message> messages,
                                               AssistantMessage assistant,
                                               List<AssistantMessage.ToolCall> toolCalls,
                                               List<AgentStep> trace,
                                               List<ToolInvocation> toolInvocations,
                                               AgentEventSink sink) {
        // 保留进入本轮前的完整历史，只在其后拼接本轮 assistant 与工具响应
        List<Message> next = new ArrayList<>(messages);
        next.add(assistant);
        List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>();
        for (AssistantMessage.ToolCall toolCall : toolCalls) {
            ToolExecution execution = toolRegistry.executeWithStats(toolCall.name(), toolCall.arguments());
            ToolInvocation invocation = new ToolInvocation(toolCall.name(), execution.costMs(), execution.success());
            toolInvocations.add(invocation);
            AgentStep stepRecord = new AgentStep(step, text, toolCall.name(), toolCall.arguments(),
                    execution.observation(), llmMs, execution.costMs(), execution.success());
            trace.add(stepRecord);
            if (sink != null) {
                sink.onToolEnd(step, invocation);
                sink.onStep(stepRecord);
            }
            responses.add(new ToolResponseMessage.ToolResponse(toolCall.id(), toolCall.name(),
                    execution.observation()));
        }
        next.add(ToolResponseMessage.builder().responses(responses).build());
        return next;
    }

    /**
     * ToolCallingManager 执行中途抛异常时的安全兜底：不再调用任何工具（避免重复执行副作用），
     * 只把本轮每个 tool_call 填成失败 Observation 回灌给模型，由模型下一轮重试或换工具。
     * 代价是拿不到本轮已成功执行的工具结果（Spring AI 没有暴露部分执行结果），对本项目只读工具可接受。
     */
    private List<Message> failedToolResponses(int step, String text, long llmMs,
                                              List<Message> messages,
                                              AssistantMessage assistant,
                                              List<AssistantMessage.ToolCall> toolCalls,
                                              RuntimeException failure,
                                              List<AgentStep> trace,
                                              List<ToolInvocation> toolInvocations,
                                              AgentEventSink sink) {
        String observation = "错误：工具执行器内部异常（" + failure.getClass().getSimpleName()
                + "），本轮工具调用未完成，可重试或改用其他工具: " + failure.getMessage();
        List<Message> next = new ArrayList<>(messages);
        next.add(assistant);
        List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>();
        for (AssistantMessage.ToolCall toolCall : toolCalls) {
            ToolInvocation invocation = new ToolInvocation(toolCall.name(), 0L, false);
            toolInvocations.add(invocation);
            AgentStep stepRecord = new AgentStep(step, text, toolCall.name(), toolCall.arguments(),
                    observation, llmMs, 0L, false);
            trace.add(stepRecord);
            if (sink != null) {
                sink.onToolEnd(step, invocation);
                sink.onStep(stepRecord);
            }
            responses.add(new ToolResponseMessage.ToolResponse(toolCall.id(), toolCall.name(), observation));
        }
        next.add(ToolResponseMessage.builder().responses(responses).build());
        return next;
    }

    private DiagnoseResponse buildResponse(String conversationId, String question, String status,
                                           String answer, int steps, long begin, List<AgentStep> trace,
                                           UsageCounter usage, List<ToolInvocation> toolInvocations) {
        return new DiagnoseResponse(conversationId, question, "fc", status, answer,
                steps, System.currentTimeMillis() - begin, usage.toTokenUsage(),
                List.copyOf(toolInvocations), trace, MDC.get("traceId"));
    }

    private long elapsedMs(long beginNanos) {
        return (System.nanoTime() - beginNanos) / 1_000_000;
    }
}
