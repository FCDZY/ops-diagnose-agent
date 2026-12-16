package com.aicoding.opsagent.core.agent;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

/**
 * 适配器：把项目的 {@link OpsTool} 翻译成 Spring AI 的 {@link ToolCallback}。
 *
 * <p>Function Calling 引擎把 name / description / inputSchema 作为 OpenAI tools 协议发给模型，
 * 模型返回结构化的 {@code tool_calls}，参数是 JSON 字符串。这样工具的实现与 Spring AI 的
 * ToolCallback 解耦，同一份 {@link OpsTool} 定义还能用于 {@code /api/agent/tools} 自检和文档。
 *
 * <p>注意：本项目的循环里工具执行仍然统一走 {@link ToolRegistry#execute}
 * （它把异常也转成 Observation，保证循环不会被打断）；这个适配器主要提供
 * 原生 Function Calling 需要的"工具定义（含参数 JSON Schema）"。
 */
public class OpsToolCallback implements ToolCallback {

    private final OpsTool tool;
    private final ToolDefinition toolDefinition;

    public OpsToolCallback(OpsTool tool) {
        this.tool = tool;
        // OpenAI tools 协议要求：工具名 + 能力描述 + 参数的 JSON Schema
        this.toolDefinition = ToolDefinition.builder()
                .name(tool.name())
                .description(tool.description())
                .inputSchema(tool.inputSchema())
                .build();
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return toolDefinition;
    }

    @Override
    public String call(String toolInput) {
        // 模型返回的 arguments 就是 JSON 字符串，OpsTool 内部自己解析成 Feign 请求对象
        return tool.execute(toolInput);
    }
}
