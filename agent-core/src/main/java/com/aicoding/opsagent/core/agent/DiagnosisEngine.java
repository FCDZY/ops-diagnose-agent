package com.aicoding.opsagent.core.agent;

import com.aicoding.opsagent.core.dto.DiagnoseResponse;

/**
 * 诊断引擎统一抽象 —— 让"手写 ReAct"和"原生 Function Calling"并列存在、按参数切换。
 *
 * <p><b>为什么需要这个接口？</b>
 * 两种引擎的"大脑"完全不同（一个靠文本 JSON 协议，一个靠 OpenAI 的 tool_calls 结构化协议），
 * 但对上层（Controller、会话记忆、诊断报告格式、SSE 事件协议）暴露的契约是一样的。
 * 有了这个接口，Controller 只需要按名字取出对应引擎：
 * <pre>
 *   POST /api/agent/diagnose?engine=react    → ReActAgent（文本协议，默认）
 *   POST /api/agent/diagnose?engine=fc       → FcAgent（原生 Function Calling）
 * </pre>
 *
 * <p>两条链路刻意共用同一份 {@link OpsTool}/{@link ToolRegistry} 工具定义、同一个
 * {@link com.aicoding.opsagent.core.memory.ConversationMemory} 和同一套 trace 结构，
 * 这样面试时可以做"控制变量"的对照：同样的题面、同样的工具，只换协议。
 */
public interface DiagnosisEngine {

    /** 引擎名，对应接口参数 ?engine=react|fc */
    String name();

    /** 同步诊断 */
    DiagnoseResponse diagnose(String conversationId, String question);

    /** 流式诊断（SSE 调用方通过 AgentEventSink 接收事件） */
    DiagnoseResponse diagnoseStream(String conversationId, String question, AgentEventSink sink);
}
