package com.aicoding.opsagent.core.dto;

/**
 * 工具元信息（用于 GET /api/agent/tools 查看当前注册了哪些工具）。
 *
 * <p>这个接口看着不起眼，但演示价值很高：
 * 面试时可以直接打开它说明"工具是自动注册的，加一个 @Component 就多一个工具，
 * 而且这份描述就是喂给大模型的提示词内容"。
 */
public record ToolInfo(
        String name,
        String description,
        String inputExample
) {
}
