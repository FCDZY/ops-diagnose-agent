package com.aicoding.opsagent.core.agent;

import com.aicoding.opsagent.core.dto.DiagnoseResponse;
import com.aicoding.opsagent.core.dto.ReActStep;
import com.aicoding.opsagent.core.dto.ToolInvocation;

import java.util.List;

/**
 * Agent 事件回调接口 —— 把"流式输出"这件事和 Web 层解耦的关键设计。
 *
 * <p>{@link ReActAgent} 只负责在合适的时机回调这些方法，<b>它完全不知道 SSE、WebFlux、
 * HttpServletResponse 的存在</b>。谁来消费这些回调由上层决定：
 * <ul>
 *   <li>SSE 接口：回调里把事件写进 {@code FluxSink}（见 AgentController）；</li>
 *   <li>WebSocket 接口：回调里写进 WebSocket session；</li>
 *   <li>单元测试：回调里往 List 里塞，断言执行顺序。</li>
 * </ul>
 * 如果直接在 Agent 里写 {@code sink.next(...)}，Agent 就被绑死在 WebFlux 上了 ——
 * 这是典型的依赖倒置（DIP）：高层模块（Agent）不依赖低层模块（Web），两者都依赖抽象。
 */
public interface AgentEventSink {

    /** 开始一轮诊断：先推一个"开始"事件，前端可以立刻渲染"智能体已开始工作"以及它有哪些工具 */
    void onStart(String conversationId, List<String> toolNames);

    /**
     * 模型原始输出的一个增量片段（delta）。
     * 注意这是"原始"输出：ReAct 要求模型输出 JSON，所以前端看到的会是
     * {@code {"thought":"我...} 这样的 JSON 片段 —— 真实、但不美观。
     * 想要漂亮的输出，等 {@link #onDone} 事件里的最终报告即可（那里是解析干净的结果）。
     */
    void onToken(String delta);

    /** 跑完一轮 ReAct（拿到一次工具观测结果，或者直接得出结论） */
    void onStep(ReActStep step);

    /** 一轮大模型调用结束（时间统计用）：round 是轮次，llmMs 是这一轮大模型调用的耗时 */
    default void onRound(int round, long llmMs) {
    }

    /** 工具开始执行（前端可据此把对应工具节点标成"调用中"） */
    default void onToolStart(int round, String toolName, String actionInput) {
    }

    /** 工具执行结束（含耗时与成败） */
    default void onToolEnd(int round, ToolInvocation invocation) {
    }

    /** 全部结束，给出最终结构化结果 */
    void onDone(DiagnoseResponse response);

    /** 出错（比如大模型 API 调用失败） */
    void onError(String message);

    /**
     * 客户端是否已经断开。
     *
     * <p>这个方法是"省钱开关"：用户在浏览器里点了关闭，SSE 连接就断了，
     * 如果不检查这个标志，ReAct 循环还会继续跑完剩下的轮次 ——
     * 每一轮都是一次真金白银的大模型调用，而且结果根本没人接收。
     */
    boolean isCancelled();
}
