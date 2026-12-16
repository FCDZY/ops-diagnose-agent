package com.aicoding.opsagent.core.agent;

/**
 * 智能体可调用工具的统一抽象（策略模式）。
 *
 * <p>这是整个 Agent 的扩展点：<b>想给智能体加能力，只需要实现这个接口并打上 @Component</b>，
 * ToolRegistry 会自动把它注册进去，FcAgent 主循环一行都不用改（开闭原则）。
 *
 * <p>为什么用"接口 + 描述"这种方式，而不是 Spring AI 的 {@code @Tool} 注解？
 * 因为本项目要自己掌控 Function Calling 循环，把每轮工具调用、耗时和结果显式暴露出来：
 * 工具的 {@link #description()} 和 {@link #inputSchema()} 会通过 Spring AI 的 ToolCallback
 * 适配器发给模型，大模型靠 tools 协议里的描述和参数 Schema 知道有哪些工具可用。
 * 而 {@link #inputExample()} 用于工具自检接口和文档展示。
 * 用框架注解虽然省事，但工具循环与耗时统计就变成黑盒了，面试讲不清。
 */
public interface OpsTool {

    /** 工具名。大模型输出的 action 字段必须等于它（如 search_logs），因此要用英文短名 */
    String name();

    /** 工具能力说明。这段文字会直接进提示词，写给大模型看的，要清楚说明"什么时候该用它" */
    String description();

    /** 入参 JSON 示例，用于工具自检和文档展示 */
    String inputExample();

    /**
     * 入参的 JSON Schema（原生 Function Calling 用）。
     *
     * <p>这段 JSON Schema 会作为 tools 协议的一部分发给模型，由模型服务端校验参数类型。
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
