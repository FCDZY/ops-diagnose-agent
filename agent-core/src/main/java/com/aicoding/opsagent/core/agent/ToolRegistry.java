package com.aicoding.opsagent.core.agent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工具注册表。
 *
 * <p><b>面试重点：这里的"注册"是怎么实现的？</b>
 * 构造方法注入 {@code List<OpsTool>} —— Spring 会把容器里所有实现了 OpsTool 的 Bean
 * 全部收集成一个 List 传给构造方法（这是 Spring 的集合注入能力）。
 * 我们再把它转成 {@code Map<工具名, 工具实例>} 供 O(1) 查找。
 * 于是"新增一个工具"= "新增一个 @Component 类"，注册动作由 Spring 自动完成，
 * 不需要 any 配置文件，也不需要改 Agent 代码。
 *
 * <p>如果后续工具多到几十个、需要做权限隔离/灰度，可以把这个 Map 换成
 * "工具元数据存数据库 + 按租户过滤"的实现，接口不变。
 */
@Component
public class ToolRegistry {

    private static final Logger log = LoggerFactory.getLogger(ToolRegistry.class);

    /** 用 LinkedHashMap 保持 Bean 的注入顺序（多个工具时，提示词里的工具清单顺序是稳定的） */
    private final Map<String, OpsTool> tools = new LinkedHashMap<>();

    public ToolRegistry(List<OpsTool> opsTools) {
        for (OpsTool tool : opsTools) {
            OpsTool previous = tools.put(tool.name(), tool);
            if (previous != null) {
                // 工具名重复会导致"模型想调 A 实际调了 B"，属于必须提前暴露的配置错误
                throw new IllegalStateException("工具名重复: " + tool.name());
            }
        }
        log.info("工具注册完成，共 {} 个工具: {}", tools.size(), tools.keySet());
    }

    /**
     * 执行指定工具。
     *
     * <p>注意这个方法<b>永远不会抛异常</b>：
     * 工具不存在、远程服务挂了、参数格式不对，都会被转成一句"错误：xxx"的文本返回。
     * 原因：在 Agent 循环里，工具的执行结果会作为 Observation 回灌给大模型，
     * 把错误也当成一种观测结果，模型才有机会自己纠正（换个工具、换个参数）。
     * 如果这里直接抛异常，整个循环就断了，Agent 也就失去了"自省"的能力。
     */
    public String execute(String toolName, String actionInput) {
        return executeWithStats(toolName, actionInput).observation();
    }

    /**
     * 带耗时与成败标记的工具执行（时间统计用）。
     * 语义与 {@link #execute} 完全一致：永不抛异常，失败也返回可读的错误文本。
     */
    public ToolExecution executeWithStats(String toolName, String actionInput) {
        OpsTool tool = tools.get(toolName);
        if (tool == null) {
            return new ToolExecution("错误：不存在名为 " + toolName + " 的工具。可用工具：" + tools.keySet()
                    + "。请从可用工具中选择一个重新调用。", 0L, false);
        }
        long begin = System.nanoTime();
        try {
            log.info("执行工具 [{}]，入参: {}", toolName, actionInput);
            String observation = tool.execute(actionInput);
            long costMs = elapsedMs(begin);
            log.info("工具 [{}] 执行完成，耗时 {}ms，观测结果长度: {}", toolName, costMs,
                    observation == null ? 0 : observation.length());
            return new ToolExecution(observation, costMs, true);
        } catch (Exception e) {
            long costMs = elapsedMs(begin);
            // 典型场景：log-service 没启动 / Nacos 里没有实例 / 参数类型不对
            log.warn("工具 [{}] 执行失败，耗时 {}ms: {}", toolName, costMs, e.getMessage());
            return new ToolExecution("错误：工具 " + toolName + " 执行失败（" + e.getClass().getSimpleName()
                    + "）：" + e.getMessage() + "。可以尝试调整参数或改用其他工具。", costMs, false);
        }
    }

    private long elapsedMs(long beginNanos) {
        return (System.nanoTime() - beginNanos) / 1_000_000;
    }

    public boolean contains(String toolName) {
        return tools.containsKey(toolName);
    }

    public List<String> names() {
        return List.copyOf(tools.keySet());
    }

    public List<OpsTool> all() {
        return List.copyOf(tools.values());
    }

    /**
     * 生成提示词里的"可用工具清单"。
     * 大模型没有内省能力，它"知道"有哪些工具，全靠我们把这段文字喂给它。
     */
    public String describeAll() {
        StringBuilder sb = new StringBuilder();
        int index = 1;
        for (OpsTool tool : tools.values()) {
            sb.append("### 工具 ").append(index++).append(": ").append(tool.name()).append('\n')
                    .append("能力说明: ").append(tool.description()).append('\n')
                    .append("入参示例: ").append(tool.inputExample()).append('\n')
                    .append('\n');
        }
        return sb.toString();
    }

    /**
     * 把注册表里的工具翻译成 Spring AI 的 {@link ToolCallback}（Function Calling 的 tools 协议用）。
     * {@link #describeAll()} 是提示词/自检用的文本版清单，与 asToolCallbacks() 共用同一份 {@link OpsTool} 定义。
     */
    public List<ToolCallback> asToolCallbacks() {
        return tools.values().stream()
                .map(OpsToolCallback::new)
                .map(callback -> (ToolCallback) callback)
                .toList();
    }
}
