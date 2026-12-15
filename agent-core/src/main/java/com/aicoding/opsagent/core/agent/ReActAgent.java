package com.aicoding.opsagent.core.agent;

import com.aicoding.opsagent.core.dto.DiagnoseResponse;
import com.aicoding.opsagent.core.dto.ReActStep;
import com.aicoding.opsagent.core.dto.TokenUsage;
import com.aicoding.opsagent.core.dto.ToolInvocation;
import com.aicoding.opsagent.core.memory.ConversationMemory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ReAct 智能体核心 —— 本项目最核心的一个类。
 *
 * <h3>一、什么是 ReAct？</h3>
 * ReAct = Reasoning（推理）+ Acting（行动）。它让大模型不再是"问一句答一句"，
 * 而是像人排查故障一样循环工作：
 * <pre>
 *   Thought      ：我现在的判断是什么、还缺什么信息
 *   Action       ：选择一个工具去拿信息
 *   Observation  ：工具返回的事实
 *   （带着新事实回到 Thought，如此往复，直到能下结论）
 * </pre>
 * 对比两种做法：
 * <ul>
 *   <li><b>纯 Prompt（不用工具）</b>：模型只能凭训练数据编，"短链接服务报错"它只能泛泛而谈，
 *       甚至会一本正经地编出不存在的日志 —— 这就是幻觉；</li>
 *   <li><b>ReAct（用工具）</b>：模型必须先拿到真实日志和真实知识文档，
 *       结论必须建立在 Observation 之上，<b>把"生成"约束成"基于证据的归纳"</b>。</li>
 * </ul>
 *
 * <h3>二、为什么手写循环，而不用 Spring AI 自带的工具调用（@Tool + 自动 function calling）？</h3>
 * 框架的自动工具调用是把 Thought/Action/Observation 藏在内部的，
 * 出了问题只能看到"模型调了个工具然后返回了结果"。
 * 手写循环换来三个东西：
 * <ol>
 *   <li><b>可解释</b>：每一轮的思考、调了哪个工具、拿到什么，全部记录成 trace 返回给前端。
 *       运维场景的结论必须可审计 —— 你凭什么说是连接池的问题？</li>
 *   <li><b>可控</b>：轮次上限、提示词、解析失败时的兜底，全在自己手里；</li>
 *   <li><b>可讲</b>：面试时能一行行讲清楚 Agent 到底是怎么运转的。</li>
 * </ol>
 * （生产中如果工具很多、需要模型原生并行调用，用框架的 function calling 更省事；
 *  这里手写是为了讲清楚原理，两者不冲突。）
 *
 * <h3>三、ReAct 循环的实现要点</h3>
 * 大模型本身是无状态的，"多轮循环"是靠我们自己维护消息列表实现的：
 * <pre>
 *   messages = [System(角色+工具清单), User(问题)]
 *   while (轮次 &lt; maxSteps) {
 *       raw = chatModel.call(messages)              // 模型输出一段 JSON
 *       action = parse(raw)                         // 解析成 Thought / Action / FinalAnswer
 *       if (有 finalAnswer) return 报告;             // 收敛，结束
 *       observation = toolRegistry.execute(...)     // 执行工具（内部走 Feign 远程调用）
 *       messages.add(Assistant(raw))                // 把模型自己的思考放回上下文
 *       messages.add(User("Observation: " + observation))  // 把工具结果放回上下文
 *   }
 * </pre>
 * 关键点：<b>每一轮都要把"模型的输出"和"工具的结果"都追加进 messages</b>，
 * 否则下一轮模型会失忆，永远在原地打转。
 */
@Component
public class ReActAgent implements DiagnosisEngine {

    private static final Logger log = LoggerFactory.getLogger(ReActAgent.class);

    private static final String STATUS_FINISHED = "FINISHED";
    private static final String STATUS_MAX_STEPS = "MAX_STEPS_REACHED";

    private final ChatModel chatModel;
    private final ToolRegistry toolRegistry;
    private final ConversationMemory conversationMemory;
    private final ObjectMapper objectMapper;

    /** ReAct 最大轮次，来自 application.yml 的 ops-agent.react.max-steps */
    private final int maxSteps;

    @Override
    public String name() {
        return "react";
    }

    public ReActAgent(ChatModel chatModel,
                      ToolRegistry toolRegistry,
                      ConversationMemory conversationMemory,
                      ObjectMapper objectMapper,
                      @Value("${ops-agent.react.max-steps:6}") int maxSteps) {
        this.chatModel = chatModel;
        this.toolRegistry = toolRegistry;
        this.conversationMemory = conversationMemory;
        this.objectMapper = objectMapper;
        this.maxSteps = maxSteps;
    }

    /**
     * 执行一次完整的 ReAct 诊断。
     *
     * @param conversationId 会话 ID，用于取历史记忆；为空表示单次对话
     * @param question       用户的自然语言提问
     */
    public DiagnoseResponse diagnose(String conversationId, String question) {
        long begin = System.currentTimeMillis();
        List<ReActStep> trace = new ArrayList<>();
        List<ToolInvocation> toolInvocations = new ArrayList<>();
        UsageCounter usage = new UsageCounter();

        // ---------- 组装初始消息 ----------
        List<Message> messages = new ArrayList<>();
        // System：定角色 + 告诉模型有哪些工具、必须按什么格式输出
        messages.add(new SystemMessage(buildSystemPrompt()));
        // User：历史记忆 + 当前问题
        messages.add(new UserMessage(buildUserMessage(conversationId, question)));

        // ---------- ReAct 主循环 ----------
        for (int step = 1; step <= maxSteps; step++) {
            log.info("===== ReAct 第 {}/{} 轮，开始调用大模型 =====", step, maxSteps);

            long llmBegin = System.nanoTime();
            String raw = callLlm(messages, usage);
            long llmMs = elapsedMs(llmBegin);
            LlmAction action = parse(raw);
            log.info("第 {} 轮 模型思考: {}", step, action.thought());

            // ---- 情况 1：模型给出了最终答案，循环收敛 ----
            if (action.hasFinalAnswer()) {
                log.info("第 {} 轮 模型给出最终诊断报告，循环结束", step);
                trace.add(new ReActStep(step, action.thought(), null, null, "（无需工具，直接给出结论）",
                        llmMs, 0L, true));
                conversationMemory.append(conversationId, question, action.finalAnswer());
                return buildResponse(conversationId, question, STATUS_FINISHED,
                        action.finalAnswer(), step, begin, trace, usage, toolInvocations);
            }

            // ---- 情况 2：模型既没给 action 也没给 finalAnswer（输出格式跑偏了）----
            if (!action.hasAction()) {
                log.warn("第 {} 轮 模型输出既无 action 也无 finalAnswer，按最终答案处理", step);
                trace.add(new ReActStep(step, action.thought(), null, null,
                        "（模型输出无法解析为工具调用，已按结论处理）", llmMs, 0L, true));
                conversationMemory.append(conversationId, question, raw);
                return buildResponse(conversationId, question, STATUS_FINISHED, raw, step, begin,
                        trace, usage, toolInvocations);
            }

            // ---- 情况 3：模型要求调用工具 ----
            // 这一行触发"工具 -> Feign -> log-service/rag-service"的完整远程调用链路。
            // 注意：工具执行失败也会返回一句错误文本，不会抛异常打断循环，
            // 模型看到错误后会自己换个参数或换个工具重试。
            ToolExecution execution = toolRegistry.executeWithStats(action.action(), action.actionInputText());
            String observation = execution.observation();
            trace.add(new ReActStep(step, action.thought(), action.action(),
                    action.actionInputText(), observation, llmMs, execution.costMs(), execution.success()));
            toolInvocations.add(new ToolInvocation(action.action(), execution.costMs(), execution.success()));

            // ---- 把这一轮的"模型输出"和"工具观测"都写回上下文，供下一轮推理使用 ----
            messages.add(new AssistantMessage(raw));
            messages.add(new UserMessage(
                    "Observation（工具 " + action.action() + " 的执行结果）：\n"
                            + observation
                            + "\n\n请继续：如果信息已经足够，输出 finalAnswer；否则继续调用工具。"));
        }

        // ---------- 轮次用尽仍未收敛：强制收尾，保证接口永远有结果返回 ----------
        log.warn("已达最大轮次 {}，强制模型给出结论", maxSteps);
        return forceFinalAnswer(conversationId, question, messages, trace, begin, usage, toolInvocations);
    }

    /**
     * 流式版本的诊断（为网关的 SSE 接口服务）。
     *
     * <p>与同步版 {@link #diagnose} 的唯一区别：大模型调用改成 {@code chatModel.stream()}，
     * 每收到一个增量片段就通过 {@link AgentEventSink#onToken} 推给前端。
     * 循环逻辑（Thought -> Action -> Observation -> 回灌上下文）完全一样。
     *
     * <p><b>为什么 Agent 要知道"取消"？</b>
     * 用户关掉浏览器后连接就断了，如果循环继续跑，剩下的几轮大模型调用全是浪费。
     * 所以每推一个 token、每开始一轮，都检查一下 {@link AgentEventSink#isCancelled()}。
     *
     * <p>注意：这个方法由调用方放在<b>独立线程</b>里执行（见 AgentController），
     * 因为它内部是阻塞式的 {@code toIterable()}，不能占用 Netty 的事件循环线程。
     */
    public DiagnoseResponse diagnoseStream(String conversationId, String question, AgentEventSink sink) {
        long begin = System.currentTimeMillis();
        List<ReActStep> trace = new ArrayList<>();
        List<ToolInvocation> toolInvocations = new ArrayList<>();
        UsageCounter usage = new UsageCounter();

        List<Message> messages = new ArrayList<>();
        messages.add(new SystemMessage(buildSystemPrompt()));
        messages.add(new UserMessage(buildUserMessage(conversationId, question)));
        sink.onStart(conversationId, toolRegistry.names());

        try {
            for (int step = 1; step <= maxSteps; step++) {
                if (sink.isCancelled()) {
                    log.info("客户端已断开，ReAct 流式循环提前结束（第 {} 轮）", step);
                    return null;
                }
                log.info("===== ReAct 流式 第 {}/{} 轮 =====", step, maxSteps);

                long llmBegin = System.nanoTime();
                String raw = streamLlm(messages, sink, usage);
                long llmMs = elapsedMs(llmBegin);
                sink.onRound(step, llmMs);
                LlmAction action = parse(raw);
                log.info("第 {} 轮 模型思考: {}", step, action.thought());

                // 情况 1：给出最终答案
                if (action.hasFinalAnswer()) {
                    ReActStep stepRecord = new ReActStep(step, action.thought(), null, null,
                            "（无需工具，直接给出结论）", llmMs, 0L, true);
                    trace.add(stepRecord);
                    sink.onStep(stepRecord);
                    conversationMemory.append(conversationId, question, action.finalAnswer());
                    DiagnoseResponse response = buildResponse(conversationId, question, STATUS_FINISHED,
                            action.finalAnswer(), step, begin, trace, usage, toolInvocations);
                    sink.onDone(response);
                    return response;
                }

                // 情况 2：格式跑偏，降级当结论
                if (!action.hasAction()) {
                    ReActStep stepRecord = new ReActStep(step, action.thought(), null, null,
                            "（模型输出无法解析为工具调用，已按结论处理）", llmMs, 0L, true);
                    trace.add(stepRecord);
                    sink.onStep(stepRecord);
                    conversationMemory.append(conversationId, question, raw);
                    DiagnoseResponse response = buildResponse(conversationId, question, STATUS_FINISHED,
                            raw, step, begin, trace, usage, toolInvocations);
                    sink.onDone(response);
                    return response;
                }

                // 情况 3：调用工具（Feign 远程调用），把观测结果作为一个 step 事件推给前端
                sink.onToolStart(step, action.action(), action.actionInputText());
                ToolExecution execution = toolRegistry.executeWithStats(action.action(), action.actionInputText());
                ToolInvocation invocation = new ToolInvocation(action.action(), execution.costMs(), execution.success());
                toolInvocations.add(invocation);
                sink.onToolEnd(step, invocation);
                ReActStep stepRecord = new ReActStep(step, action.thought(), action.action(),
                        action.actionInputText(), execution.observation(),
                        llmMs, execution.costMs(), execution.success());
                trace.add(stepRecord);
                sink.onStep(stepRecord);

                messages.add(new AssistantMessage(raw));
                messages.add(new UserMessage(
                        "Observation（工具 " + action.action() + " 的执行结果）：\n" + execution.observation()
                                + "\n\n请继续：如果信息已经足够，输出 finalAnswer；否则继续调用工具。"));
            }

            // 轮次用尽：流式地强制收尾
            log.warn("已达最大轮次 {}，流式强制模型给出结论", maxSteps);
            messages.add(new UserMessage(
                    "已达到最大推理轮次限制。请立即基于上面所有 Observation 中已经获取到的事实，"
                            + "输出 finalAnswer（Markdown 格式的完整诊断报告）。只输出一个 JSON 对象。"));
            long llmBegin = System.nanoTime();
            String raw = streamLlm(messages, sink, usage);
            long llmMs = elapsedMs(llmBegin);
            sink.onRound(trace.size() + 1, llmMs);
            LlmAction action = parse(raw);
            String answer = action.hasFinalAnswer() ? action.finalAnswer() : raw;
            ReActStep stepRecord = new ReActStep(trace.size() + 1, action.thought(), null, null,
                    "（达到最大轮次，强制收敛）", llmMs, 0L, true);
            trace.add(stepRecord);
            sink.onStep(stepRecord);
            conversationMemory.append(conversationId, question, answer);
            DiagnoseResponse response = buildResponse(conversationId, question, STATUS_MAX_STEPS,
                    answer, trace.size(), begin, trace, usage, toolInvocations);
            sink.onDone(response);
            return response;

        } catch (Exception e) {
            // 客户端主动断开会被我们抛出的 CancellationException 打断，这不是错误，不用报给前端
            if (e instanceof CancellationException) {
                log.info("客户端断开连接，流式诊断结束");
                return null;
            }
            log.error("流式诊断失败", e);
            sink.onError("诊断执行失败：" + e.getClass().getSimpleName() + " - " + e.getMessage()
                    + "（常见原因：未配置 DEEPSEEK_API_KEY、网络不通、余额不足）");
            return null;
        }
    }

    /**
     * 流式调用大模型，边收边推，最后返回完整文本。
     *
     * <p>关键的一行是 {@code .toIterable()}：Spring AI 的 {@code chatModel.stream()} 返回的是
     * Reactor 的 {@code Flux<ChatResponse>}（非阻塞、回调式），
     * 而 ReAct 循环是顺序逻辑（必须等这一轮模型说完才能去调工具）。
     * {@code toIterable()} 把响应式流桥接回阻塞式遍历，两种编程模型就能共存了。
     * 因为它是阻塞的，所以调用方必须把整个循环放到独立的弹性线程池上执行。
     */
    private String streamLlm(List<Message> messages, AgentEventSink sink, UsageCounter usage) {
        StringBuilder full = new StringBuilder();
        TokenUsage lastUsage = TokenUsage.ZERO;
        for (ChatResponse chunk : chatModel.stream(new Prompt(messages)).toIterable()) {
            if (sink.isCancelled()) {
                throw new CancellationException("客户端已断开，停止大模型流式输出");
            }
            String delta = (chunk.getResult() == null || chunk.getResult().getOutput() == null)
                    ? null : chunk.getResult().getOutput().getText();
            if (delta != null && !delta.isEmpty()) {
                full.append(delta);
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
        log.debug("流式输出完成，本轮共 {} 个字符", full.length());
        return full.toString();
    }

    /**
     * 调用大模型。
     *
     * <p>这里刻意用最底层的 {@link ChatModel#call(Prompt)} 而不是更"高级"的 ChatClient 链式 API：
     * 我们要完全掌控消息序列（自己往 messages 里塞 Assistant 和 Observation），
     * 用底层 API 的语义最清晰。
     *
     * <p>模型名、温度等参数在 application.yml 的 {@code spring.ai.openai.chat.options} 里配置，
     * 代码里不再硬编码，换模型（如从 deepseek-chat 换到 qwen）不用改代码。
     */
    private String callLlm(List<Message> messages, UsageCounter usage) {
        ChatResponse response = chatModel.call(new Prompt(messages));
        usage.add(response);
        String text = response.getResult().getOutput().getText();
        log.debug("大模型原始输出:\n{}", text);
        return text == null ? "" : text;
    }

    /**
     * 解析模型输出为 {@link LlmAction}。
     *
     * <p>大模型的输出是不稳定的，这段解析逻辑是整个类最需要"防呆"的地方：
     * <ol>
     *   <li>模型可能把 JSON 包在 ```json 代码块里 —— 先剥掉围栏；</li>
     *   <li>模型可能在 JSON 前后加一句"好的，我来分析" —— 只取第一个 { 到最后一个 } 之间的内容；</li>
     *   <li>实在解析不出来 —— <b>不抛异常，而是把整段输出当成最终答案</b>。
     *       这是很重要的降级策略：宁可返回一份格式不完美的报告，也不要在用户面前崩掉。</li>
     * </ol>
     */
    private LlmAction parse(String raw) {
        String text = stripCodeFence(raw);
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start >= 0 && end > start) {
            String json = text.substring(start, end + 1);
            try {
                JsonNode node = objectMapper.readTree(json);
                return new LlmAction(
                        textValue(node, "thought"),
                        textValue(node, "action"),
                        node.get("actionInput"),
                        textValue(node, "finalAnswer"));
            } catch (Exception e) {
                String snippet = json.length() > 200 ? json.substring(0, 200) + "…" : json;
                log.warn("模型输出不是合法 JSON，尝试宽松解析。原文片段: {}", snippet);
                LlmAction lenient = parseLenient(json);
                if (lenient != null) {
                    return lenient;
                }
                log.warn("宽松解析也失败，降级为最终答案处理。原文片段: {}", snippet);
            }
        }
        // 降级：模型直接输出了一篇报告（没按 JSON 格式来）
        return LlmAction.ofFinalAnswer("模型未按 JSON 格式输出，已将其内容直接作为诊断结论", raw);
    }

    /**
     * 宽松解析（兜底）：模型偶尔会在 thought 里写出<b>未转义的英文双引号</b>，
     * 例如 {@code "thought":"现在针对"数据库连接池 超时"检索知识库","action":"search_knowledge"}，
     * 这会让整段 JSON 不合法（JSON 字符串里的双引号必须转义成 \"）。
     * 由于这一轮本质上仍然是“调用工具”，直接降级成最终答案会把原始 JSON 当报告返回给用户，
     * 所以这里用正则把关键字段抠出来：
     * <ul>
     *   <li>{@code action}：{"action":"xxx"} 的值（工具名不会有引号，直接匹配）；</li>
     *   <li>{@code actionInput}：找到 "actionInput" 后的第一个 {，按花括号配对切出来再按正常 JSON 解析；</li>
     *   <li>{@code thought}/{@code finalAnswer}：从字段值开头一直截到下一个已知字段名前（因为值里可能含引号）。</li>
     * </ul>
     * 抠不出 action 或 finalAnswer（至少一个）就返回 null，让调用方继续走整体降级。
     */
    private LlmAction parseLenient(String json) {
        String action = regexField(json, "\"action\"\\s*:\\s*\"([^\"]*)\"", 1);
        String finalAnswer = regexField(json, "\"finalAnswer\"\\s*:\\s*\"(.*)\"\\s*\\}\\s*$", 1);
        String thought = regexField(json, "\"thought\"\\s*:\\s*\"(.*?)\"\\s*,\\s*\"(?:action|finalAnswer)\"", 1);
        if (action == null && finalAnswer == null) {
            return null;
        }
        return new LlmAction(thought == null ? "" : thought, action, extractActionInput(json), finalAnswer);
    }

    private String regexField(String text, String regex, int group) {
        Matcher matcher = Pattern.compile(regex, Pattern.DOTALL).matcher(text);
        return matcher.find() ? matcher.group(group) : null;
    }

    /** 从宽松 JSON 里按花括号配对切出 actionInput 对象（这一段本身通常是合法 JSON） */
    private JsonNode extractActionInput(String json) {
        int idx = json.indexOf("\"actionInput\"");
        int brace = idx < 0 ? -1 : json.indexOf('{', idx);
        if (brace < 0) {
            return null;
        }
        int depth = 0;
        boolean inString = false;
        boolean escape = false;
        for (int i = brace; i < json.length(); i++) {
            char c = json.charAt(i);
            if (inString) {
                if (escape) {
                    escape = false;
                } else if (c == '\\') {
                    escape = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    try {
                        return objectMapper.readTree(json.substring(brace, i + 1));
                    } catch (Exception e) {
                        log.warn("actionInput 宽松解析失败: {}", e.getMessage());
                        return null;
                    }
                }
            }
        }
        return null;
    }

    /**
     * 轮次用尽后的强制收尾：再问模型一次"基于已有观测直接给结论"。
     * 这样即使模型前面一直在绕圈，用户依然能拿到一份（基于真实工具结果的）报告。
     */
    private DiagnoseResponse forceFinalAnswer(String conversationId, String question,
                                              List<Message> messages, List<ReActStep> trace, long begin,
                                              UsageCounter usage, List<ToolInvocation> toolInvocations) {
        messages.add(new UserMessage(
                "已达到最大推理轮次限制。请立即基于上面所有 Observation 中已经获取到的事实，"
                        + "输出 finalAnswer（Markdown 格式的完整诊断报告）。"
                        + "如果某些信息确实缺失，就在报告中如实说明“信息不足”，不要编造。"
                        + "只输出一个 JSON 对象。"));

        long llmBegin = System.nanoTime();
        String raw = callLlm(messages, usage);
        long llmMs = elapsedMs(llmBegin);
        LlmAction action = parse(raw);
        String answer = action.hasFinalAnswer() ? action.finalAnswer() : raw;
        trace.add(new ReActStep(trace.size() + 1, action.thought(), null, null,
                "（达到最大轮次，强制收敛）", llmMs, 0L, true));

        conversationMemory.append(conversationId, question, answer);
        return buildResponse(conversationId, question, STATUS_MAX_STEPS, answer, trace.size(), begin,
                trace, usage, toolInvocations);
    }

    /**
     * 系统提示词 —— Agent 的"大脑说明书"。
     *
     * <p>三块内容缺一不可：
     * <ol>
     *   <li><b>角色</b>：让它用 SRE 的口吻和标准给结论；</li>
     *   <li><b>工具清单</b>：由 {@link ToolRegistry#describeAll()} 动态生成 ——
     *       加一个工具，提示词自动更新，不用改这里的代码；</li>
     *   <li><b>输出格式</b>：严格的 JSON 约定，这是循环能解析出 Action 的前提。</li>
     * </ol>
     */
    private String buildSystemPrompt() {
        return """
                你是一位资深的 SRE 运维诊断专家，正在使用 ReAct（Reasoning + Acting）模式排查线上故障。

                你的工作方式：每一轮先思考（Thought），然后二选一 ——
                要么调用一个工具去获取更多信息（Action），要么在信息足够时给出最终诊断报告（finalAnswer）。

                # 可用工具
                %s
                # 输出格式（必须严格遵守）
                每次回复只输出一个 JSON 对象，不要输出任何解释文字，不要使用 markdown 代码块标记。

                需要调用工具时，输出：
                {"thought":"我为什么要调这个工具、想验证什么","action":"工具名","actionInput":{"参数名":"参数值"}}

                可以给出结论时，输出：
                {"thought":"我基于哪些证据得出了什么结论","finalAnswer":"Markdown 格式的完整诊断报告"}

                # 诊断报告（finalAnswer）的格式要求
                必须使用 Markdown，并包含以下小节：
                ## 一、故障现象
                ## 二、根因分析
                ## 三、证据链（引用具体的日志时间、线程和内容，以及引用的知识文档标题）
                ## 四、处理建议（分"立即止血"和"长期优化"两档）

                # 铁律
                1. action 必须是上面列出的工具名之一，绝对不要自己发明工具名。
                2. 不要臆造日志内容或知识文档内容，所有结论必须来自工具返回的 Observation。
                3. 如果日志里确实没有明显异常，就如实说明"未发现异常"，绝不编造故障。
                4. 最多执行 %d 轮，达到上限前必须给出 finalAnswer。
                5. 推荐路径：先用 search_logs 看 ERROR 定位现象，再用 search_logs 看 WARN 找更早的线索，
                   然后针对现象用 search_knowledge 查标准处置方案，最后汇总成报告。
                """.formatted(toolRegistry.describeAll(), maxSteps);
    }

    /** 用户消息 = 历史记忆 + 当前问题 */
    private String buildUserMessage(String conversationId, String question) {
        String history = conversationMemory.render(conversationId);
        return (history.isEmpty() ? "" : history + "\n")
                + "【当前问题】\n" + question
                + "\n\n请开始第一轮思考。";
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

    /** 剥掉 ```json ... ``` 围栏 */
    private String stripCodeFence(String raw) {
        String text = raw == null ? "" : raw.trim();
        if (text.startsWith("```")) {
            int firstLineEnd = text.indexOf('\n');
            int lastFence = text.lastIndexOf("```");
            if (firstLineEnd > 0 && lastFence > firstLineEnd) {
                text = text.substring(firstLineEnd + 1, lastFence).trim();
            }
        }
        return text;
    }

    private String textValue(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        return value.isTextual() ? value.asText() : value.toString();
    }
}
