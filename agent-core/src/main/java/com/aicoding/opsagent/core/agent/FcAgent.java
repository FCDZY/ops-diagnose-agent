package com.aicoding.opsagent.core.agent;

import com.aicoding.opsagent.core.dto.DiagnoseResponse;
import com.aicoding.opsagent.core.dto.ReActStep;
import com.aicoding.opsagent.core.dto.TokenUsage;
import com.aicoding.opsagent.core.dto.ToolInvocation;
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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 原生 Function Calling 智能体 —— 与手写 ReAct 并列的第二种引擎。
 *
 * <h3>一、它和 {@link ReActAgent} 的区别是什么？</h3>
 * <table border="1">
 *   <tr><th></th><th>手写 ReAct</th><th>原生 Function Calling</th></tr>
 *   <tr><td>工具协议</td><td>把工具清单写进提示词，模型输出 JSON 文本
 *       {@code {"thought":"...","action":"...","actionInput":{...}}}</td>
 *       <td>把工具定义（含 JSON Schema）作为 OpenAI 的 {@code tools} 参数发给模型，
 *       模型返回结构化的 {@code tool_calls}（id/name/arguments）</td></tr>
 *   <tr><td>解析</td><td>自己解析文本 JSON，要处理代码块围栏、格式跑偏等</td>
 *       <td>不用解析：tool_calls 是模型协议层的结构化字段</td></tr>
 *   <tr><td>循环</td><td>自己写 while + 拼 Observation 文本</td>
 *       <td>这里同样自己写 while（关闭 Spring AI 的内部自动执行），以便记录 trace</td></tr>
 *   <tr><td>一次轮次</td><td>一次只能调一个工具</td><td>一次可以并行调多个工具</td></tr>
 * </table>
 *
 * <p>两者<b>共用同一份 {@link OpsTool} 工具定义</b>：ReAct 用 inputExample 拼提示词，
 * Function Calling 用 inputSchema 作为 tools 的 JSON Schema。
 * 参数名沿用 Spring AI 的默认约定：用 {@code internalToolExecutionEnabled=false}
 * 关掉框架的自动执行，手动执行 {@code tool_calls} 并把结果作为 {@code ToolResponseMessage} 回灌，
 * 这样每一轮调用了什么工具、拿到了什么结果，都能记录成 {@link ReActStep} 返回前端。
 *
 * <h3>二、消息序列长什么样？</h3>
 * <pre>
 *   System(角色 + 报告格式要求)
 *   User(历史记忆 + 当前问题)
 *   while (轮次 &lt; maxSteps) {
 *       response = chatModel.call(Prompt(messages, toolsOptions))
 *       assistant = response.getResult().getOutput()
 *       if (assistant.getToolCalls().isEmpty()) return assistant.getText()   // 最终报告
 *       messages.add(assistant)                                             // 模型发起 tool_calls
 *       messages.add(ToolResponseMessage(toolResults...))                   // 工具结果回灌
 *   }
 * </pre>
 */
@Component
public class FcAgent implements DiagnosisEngine {

    /** 引擎名：接口参数 ?engine=fc 时选中本引擎 */
    public static final String NAME = "fc";

    private static final Logger log = LoggerFactory.getLogger(FcAgent.class);

    private static final String STATUS_FINISHED = "FINISHED";
    private static final String STATUS_MAX_STEPS = "MAX_STEPS_REACHED";

    /** 轮次用尽后的强制收尾指令 */
    private static final String MAX_STEPS_PROMPT =
            "已达到最大推理轮次限制。请立即基于上面所有工具返回的结果，直接输出 Markdown 格式的完整诊断报告，"
                    + "不要再调用任何工具。如果某些信息确实缺失，就在报告中如实说明“信息不足”，不要编造。";

    private static final String FINAL_STEP_OBSERVATION = "（Function Calling：模型直接输出诊断报告）";

    private final ChatModel chatModel;
    private final ToolRegistry toolRegistry;
    private final ConversationMemory conversationMemory;

    /** 最大轮次，与 ReAct 共用同一配置项，保证对照实验时预算一致 */
    private final int maxSteps;

    public FcAgent(ChatModel chatModel,
                   ToolRegistry toolRegistry,
                   ConversationMemory conversationMemory,
                   @Value("${ops-agent.react.max-steps:6}") int maxSteps) {
        this.chatModel = chatModel;
        this.toolRegistry = toolRegistry;
        this.conversationMemory = conversationMemory;
        this.maxSteps = maxSteps;
    }

    @Override
    public String name() {
        return NAME;
    }

    // ==================== 同步版 ====================

    /**
     * 执行一次完整的原生 Function Calling 诊断。
     *
     * @param conversationId 会话 ID，用于取历史记忆；为空表示单次对话
     * @param question       用户的自然语言提问
     */
    @Override
    public DiagnoseResponse diagnose(String conversationId, String question) {
        long begin = System.currentTimeMillis();
        List<ReActStep> trace = new ArrayList<>();
        List<ToolInvocation> toolInvocations = new ArrayList<>();
        UsageCounter usage = new UsageCounter();

        // ---------- 组装初始消息（与 ReAct 引擎完全相同的记忆/问题拼法）----------
        List<Message> messages = new ArrayList<>();
        messages.add(new SystemMessage(buildSystemPrompt()));
        messages.add(new UserMessage(buildUserMessage(conversationId, question)));

        // tools 选项：把工具定义随请求发给模型，同时关闭框架自动执行（手动执行才能记录 trace）
        ChatOptions toolsOptions = toolOptions();

        for (int step = 1; step <= maxSteps; step++) {
            log.info("===== FC 第 {}/{} 轮，开始调用大模型 =====", step, maxSteps);

            long llmBegin = System.nanoTime();
            ChatResponse response = chatModel.call(new Prompt(messages, toolsOptions));
            long llmMs = elapsedMs(llmBegin);
            usage.add(response);
            AssistantMessage assistant = response.getResult().getOutput();
            String text = assistant.getText();
            List<AssistantMessage.ToolCall> toolCalls = assistant.getToolCalls();

            // ---- 情况 1：模型没有发起工具调用 —— 它直接给出了最终报告，循环收敛 ----
            if (toolCalls == null || toolCalls.isEmpty()) {
                log.info("第 {} 轮 模型直接输出最终诊断报告，循环结束", step);
                String answer = text == null ? "" : text;
                trace.add(new ReActStep(step, null, null, null, FINAL_STEP_OBSERVATION, llmMs, 0L, true));
                conversationMemory.append(conversationId, question, answer);
                return buildResponse(conversationId, question, STATUS_FINISHED, answer, step, begin,
                        trace, usage, toolInvocations);
            }

            // ---- 情况 2：模型请求调用工具（一次可能并行多个）----
            // 先把"模型发起调用的这条消息"原样放进上下文：它携带 tool_calls，且带 id，
            // 后面的 ToolResponseMessage 必须用相同的 id 才能对应上，否则下一轮请求会被模型 API 拒绝。
            messages.add(assistant);
            List<ToolResponseMessage.ToolResponse> toolResponses = new ArrayList<>();
            for (AssistantMessage.ToolCall toolCall : toolCalls) {
                log.info("第 {} 轮 模型发起工具调用: {}({})",
                        step, toolCall.name(), toolCall.arguments());
                // 工具执行失败也会得到一句错误文本 Observation，不会打断循环，
                // 模型看到后可以自己换参数或换工具重试
                ToolExecution execution = toolRegistry.executeWithStats(toolCall.name(), toolCall.arguments());
                String observation = execution.observation();
                trace.add(new ReActStep(step, text, toolCall.name(), toolCall.arguments(), observation,
                        llmMs, execution.costMs(), execution.success()));
                toolInvocations.add(new ToolInvocation(toolCall.name(), execution.costMs(), execution.success()));
                toolResponses.add(new ToolResponseMessage.ToolResponse(
                        toolCall.id(), toolCall.name(), observation));
            }
            // 把所有工具结果作为一条 ToolResponseMessage 回灌，模型下一轮据此继续推理
            messages.add(ToolResponseMessage.builder().responses(toolResponses).build());
        }

        // ---------- 轮次用尽仍未收敛：强制收尾，保证接口永远有结果返回 ----------
        log.warn("已达最大轮次 {}，强制模型给出结论", maxSteps);
        return forceFinalAnswer(conversationId, question, messages, trace, begin, null, usage, toolInvocations);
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
    @Override
    public DiagnoseResponse diagnoseStream(String conversationId, String question, AgentEventSink sink) {
        long begin = System.currentTimeMillis();
        List<ReActStep> trace = new ArrayList<>();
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
                log.info("===== FC 流式 第 {}/{} 轮 =====", step, maxSteps);

                long llmBegin = System.nanoTime();
                ChatResponse full = streamAssistant(messages, toolsOptions, sink, usage);
                long llmMs = elapsedMs(llmBegin);
                sink.onRound(step, llmMs);
                AssistantMessage assistant = full.getResult().getOutput();
                String text = assistant.getText();
                List<AssistantMessage.ToolCall> toolCalls = assistant.getToolCalls();

                // ---- 情况 1：模型直接给出最终报告 ----
                if (toolCalls == null || toolCalls.isEmpty()) {
                    String answer = text == null ? "" : text;
                    ReActStep stepRecord = new ReActStep(step, null, null, null, FINAL_STEP_OBSERVATION,
                            llmMs, 0L, true);
                    trace.add(stepRecord);
                    sink.onStep(stepRecord);
                    conversationMemory.append(conversationId, question, answer);
                    DiagnoseResponse response = buildResponse(conversationId, question, STATUS_FINISHED,
                            answer, step, begin, trace, usage, toolInvocations);
                    sink.onDone(response);
                    return response;
                }

                // ---- 情况 2：模型发起工具调用 ----
                messages.add(assistant);
                List<ToolResponseMessage.ToolResponse> toolResponses = new ArrayList<>();
                for (AssistantMessage.ToolCall toolCall : toolCalls) {
                    if (sink.isCancelled()) {
                        log.info("客户端已断开，停止执行剩余工具调用");
                        return null;
                    }
                    sink.onToolStart(step, toolCall.name(), toolCall.arguments());
                    ToolExecution execution = toolRegistry.executeWithStats(toolCall.name(), toolCall.arguments());
                    ToolInvocation invocation = new ToolInvocation(toolCall.name(),
                            execution.costMs(), execution.success());
                    toolInvocations.add(invocation);
                    sink.onToolEnd(step, invocation);
                    ReActStep stepRecord = new ReActStep(step, text, toolCall.name(),
                            toolCall.arguments(), execution.observation(),
                            llmMs, execution.costMs(), execution.success());
                    trace.add(stepRecord);
                    sink.onStep(stepRecord);
                    toolResponses.add(new ToolResponseMessage.ToolResponse(
                            toolCall.id(), toolCall.name(), execution.observation()));
                }
                messages.add(ToolResponseMessage.builder().responses(toolResponses).build());
            }

            // ---- 轮次用尽：流式强制收尾 ----
            log.warn("已达最大轮次 {}，流式强制模型给出结论", maxSteps);
            return forceFinalAnswer(conversationId, question, messages, trace, begin, sink,
                    usage, toolInvocations);

        } catch (Exception e) {
            if (e instanceof CancellationException) {
                log.info("客户端断开连接，Function Calling 流式诊断结束");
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
    private ChatResponse streamAssistant(List<Message> messages, ChatOptions options, AgentEventSink sink,
                                        UsageCounter usage) {
        Prompt prompt = (options == null) ? new Prompt(messages) : new Prompt(messages, options);
        Flux<ChatResponse> flux = chatModel.stream(prompt);

        AtomicReference<ChatResponse> aggregated = new AtomicReference<>();
        Flux<ChatResponse> stream = new MessageAggregator().aggregate(flux, aggregated::set);
        TokenUsage lastUsage = TokenUsage.ZERO;

        for (ChatResponse chunk : stream.toIterable()) {
            if (sink.isCancelled()) {
                throw new CancellationException("客户端已断开，停止 Function Calling 流式输出");
            }
            if (chunk == null || chunk.getResult() == null || chunk.getResult().getOutput() == null) {
                continue;
            }
            String delta = chunk.getResult().getOutput().getText();
            if (delta != null && !delta.isEmpty()) {
                sink.onToken(delta);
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
                                              List<Message> messages, List<ReActStep> trace,
                                              long begin, AgentEventSink sink,
                                              UsageCounter usage, List<ToolInvocation> toolInvocations) {
        messages.add(new UserMessage(MAX_STEPS_PROMPT));

        String answer;
        long llmBegin = System.nanoTime();
        if (sink == null) {
            ChatResponse response = chatModel.call(new Prompt(messages));
            usage.add(response);
            answer = response.getResult().getOutput().getText();
        } else {
            ChatResponse full = streamAssistant(messages, null, sink, usage);
            answer = full.getResult().getOutput().getText();
        }
        long llmMs = elapsedMs(llmBegin);
        answer = answer == null ? "" : answer;

        // 轮次口径与 ReAct 引擎对齐：steps = 大模型调用轮数（循环次数），
        // 不是 trace 条数 —— FC 一轮可能并行调多个工具，trace 条数会大于轮数。
        int finalRound = maxSteps + 1;
        ReActStep stepRecord = new ReActStep(finalRound, null, null, null,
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

    // ==================== 工具与提示词 ====================

    /**
     * 原生 Function Calling 的选项。
     *
     * <ul>
     *   <li>{@code toolCallbacks}：把工具定义（JSON Schema）随请求发给模型；</li>
     *   <li>{@code internalToolExecutionEnabled(false)}：<b>关闭 Spring AI 的内部自动执行</b>。
     *       如果不关，框架会在 ChatModel 内部自动跑完工具循环并直接返回最终文本，
     *       我们就看不到每一轮调用了什么工具，也就没法记录 trace 给前端。</li>
     * </ul>
     *
     * <p>模型名 / temperature / max-tokens 等其它参数不在这里设置（保持 null），
     * 框架会从 application.yml 的 {@code spring.ai.openai.chat.options} 默认值合并进来。
     */
    private ChatOptions toolOptions() {
        return ToolCallingChatOptions.builder()
                .toolCallbacks(toolRegistry.asToolCallbacks())
                .internalToolExecutionEnabled(false)
                .build();
    }

    /**
     * 系统提示词 —— 原生 Function Calling 模式下，工具清单由 tools 协议字段自动注入，
     * 不需要像 ReAct 那样把工具清单写进提示词，提示词只保留角色、铁律和报告格式。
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

    /** 用户消息 = 历史记忆 + 当前问题（与 ReAct 引擎保持一致，保证对照公平） */
    private String buildUserMessage(String conversationId, String question) {
        String history = conversationMemory.render(conversationId);
        return (history.isEmpty() ? "" : history + "\n")
                + "【当前问题】\n" + question;
    }

    private DiagnoseResponse buildResponse(String conversationId, String question, String status,
                                           String answer, int steps, long begin, List<ReActStep> trace,
                                           UsageCounter usage, List<ToolInvocation> toolInvocations) {
        return new DiagnoseResponse(conversationId, question, name(), status, answer,
                steps, System.currentTimeMillis() - begin, usage.toTokenUsage(),
                List.copyOf(toolInvocations), trace, MDC.get("traceId"));
    }

    private long elapsedMs(long beginNanos) {
        return (System.nanoTime() - beginNanos) / 1_000_000;
    }
}
