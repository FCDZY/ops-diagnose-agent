package com.aicoding.opsagent.core.agent;

import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ToolRegistry 单元测试：不启动 Spring、不调用远程服务、不调用大模型。
 */
class ToolRegistryTest {

    private static OpsTool tool(String name, String observation) {
        return new OpsTool() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String description() {
                return "测试工具 " + name;
            }

            @Override
            public String inputExample() {
                return "{\"k\":\"v\"}";
            }

            @Override
            public String inputSchema() {
                return "{\"type\":\"object\",\"properties\":{}}";
            }

            @Override
            public String execute(String actionInput) {
                return observation;
            }
        };
    }

    @Test
    void executesToolAndRecordsTiming() {
        ToolRegistry registry = new ToolRegistry(List.of(tool("search_logs", "观测结果")));

        ToolExecution execution = registry.executeWithStats("search_logs", "{}");

        assertThat(execution.observation()).isEqualTo("观测结果");
        assertThat(execution.success()).isTrue();
        assertThat(execution.costMs()).isGreaterThanOrEqualTo(0);
        assertThat(registry.execute("search_logs", "{}")).isEqualTo("观测结果");
        assertThat(registry.contains("search_logs")).isTrue();
        assertThat(registry.names()).containsExactly("search_logs");
        assertThat(registry.describeAll()).contains("### 工具 1: search_logs");
    }

    @Test
    void unknownToolReturnsErrorTextInsteadOfThrowing() {
        ToolRegistry registry = new ToolRegistry(List.of(tool("search_logs", "ok")));

        ToolExecution execution = registry.executeWithStats("nope", "{}");

        assertThat(execution.success()).isFalse();
        assertThat(execution.costMs()).isZero();
        assertThat(execution.observation()).contains("不存在名为 nope");
    }

    @Test
    void toolExceptionIsConvertedToObservation() {
        OpsTool boom = new OpsTool() {
            @Override
            public String name() {
                return "boom";
            }

            @Override
            public String description() {
                return "总是抛异常的工具";
            }

            @Override
            public String inputExample() {
                return "{}";
            }

            @Override
            public String inputSchema() {
                return "{\"type\":\"object\",\"properties\":{}}";
            }

            @Override
            public String execute(String actionInput) {
                throw new IllegalStateException("boom");
            }
        };
        ToolRegistry registry = new ToolRegistry(List.of(boom));

        ToolExecution execution = registry.executeWithStats("boom", "{}");

        assertThat(execution.success()).isFalse();
        assertThat(execution.observation()).contains("IllegalStateException").contains("boom");
    }

    @Test
    void duplicateToolNameFailsFast() {
        assertThatThrownBy(() -> new ToolRegistry(List.of(tool("dup", "a"), tool("dup", "b"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("工具名重复");
    }

    @Test
    void convertsToolsToFunctionCallingCallbacks() {
        ToolRegistry registry = new ToolRegistry(List.of(tool("search_logs", "ok"), tool("search_knowledge", "ok")));

        List<ToolCallback> callbacks = registry.asToolCallbacks();

        assertThat(callbacks).hasSize(2);
        assertThat(callbacks.get(0).getToolDefinition().name()).isEqualTo("search_logs");
        assertThat(callbacks.get(1).getToolDefinition().name()).isEqualTo("search_knowledge");
    }
}
