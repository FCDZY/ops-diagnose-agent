package com.aicoding.opsagent.core.agent;

/**
 * 智能体可调用工具的统一抽象（策略模式）。
 *
 * <p>这是整个 Agent 的扩展点：<b>想给智能体加能力，只需要实现这个接口并打上 @Component</b>，
 * ToolRegistry 会自动把它注册进去，ReActAgent 主循环一行都不用改（开闭原则）。
 *
 * <p>为什么用"接口 + 描述"这种方式，而不是 Spring AI 的 {@code @Tool} 注解？
 * 因为本项目要手写 ReAct 循环、把 Thought/Action/Observation 显式暴露出来：
 * 工具的 {@link #description()} 和 {@link #inputExample()} 会被拼进提示词，
 * 大模型就是靠这段文字"知道"自己有哪些工具可用的。
 * 用框架注解虽然省事，但工具是怎么被模型发现的这件事就变成黑盒了，面试讲不清。
 */
public interface OpsTool {

    /** 工具名。大模型输出的 action 字段必须等于它（如 search_logs），因此要用英文短名 */
    String name();

    /** 工具能力说明。这段文字会直接进提示词，写给大模型看的，要清楚说明"什么时候该用它" */
    String description();

    /** 入参 JSON 示例，同样会进提示词，告诉模型这个工具的参数长什么样 */
    String inputExample();

    /**
     * 入参的 JSON Schema（原生 Function Calling 用）。
     *
     * <p>手写 ReAct 引擎用 {@link #inputExample()} 让模型“看示例学格式”；
     * Function Calling 引擎则把这段 JSON Schema 作为 tools 协议的一部分发给模型，
     * 由模型服务端校验参数类型。同一个工具定义因此可以同时服务两种协议。
     */
    String inputSchema();

    /**
     * 执行工具。
     *
     * @param actionInput 大模型给出的 actionInput，是原始 JSON 字符串（可能缺字段、可能多字段）
     * @return 给大模型看的观测结果（Observation）。注意：<b>返回的是"人话"而不是原始 JSON</b>，
     *         需要在这里把远程返回的结构化数据压缩成紧凑文本，否则会把模型上下文塞爆
     */
    String execute(String actionInput);
}
