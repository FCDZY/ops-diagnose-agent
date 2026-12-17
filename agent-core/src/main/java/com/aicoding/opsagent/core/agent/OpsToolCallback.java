package com.aicoding.opsagent.core.agent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

/**
 * 适配器：把项目的 {@link OpsTool} 翻译成 Spring AI 的 {@link ToolCallback}。
 *
 * <p>Function Calling 引擎把 name / description / inputSchema 作为 OpenAI tools 协议发给模型，
 * 模型返回结构化的 {@code tool_calls}，参数是 JSON 字符串。这样工具的实现与 Spring AI 的
 * ToolCallback 解耦，同一份 {@link OpsTool} 定义还能用于 {@code /api/agent/tools} 自检和文档。
 *
 * <p>Spring AI 2.0 的 {@code ToolCallingManager} 在执行工具时会调用这里的方法，
 * 所以这里同时负责三件事：异常转成错误 Observation（不打断循环）、统计每次调用耗时与成败
 * （通过 {@link ToolInvocationRecorder} 交给 Agent 组装 trace）、把工具定义和入参原样转给 {@link OpsTool}。
 */
public class OpsToolCallback implements ToolCallback {

    private static final Logger log = LoggerFactory.getLogger(OpsToolCallback.class);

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
        return call(toolInput, null);
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        long begin = System.nanoTime();
        boolean success = true;
        try {
            // 模型返回的 arguments 就是 JSON 字符串，OpsTool 内部自己解析成 Feign 请求对象
            return tool.execute(toolInput);
        } catch (RuntimeException e) {
            success = false;
            log.warn("工具 [{}] 执行失败: {}", tool.name(), e.getMessage());
            return "错误：工具 " + tool.name() + " 执行失败（" + e.getClass().getSimpleName()
                    + "）：" + e.getMessage() + "。可以尝试调整参数或改用其他工具。";
        } finally {
            ToolInvocationRecorder.record(tool.name(),
                    (System.nanoTime() - begin) / 1_000_000, success);
        }
    }
}
