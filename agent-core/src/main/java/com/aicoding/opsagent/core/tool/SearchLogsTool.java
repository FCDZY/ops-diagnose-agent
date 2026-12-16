package com.aicoding.opsagent.core.tool;

import com.aicoding.opsagent.core.agent.OpsTool;
import com.aicoding.opsagent.core.dto.LogEntry;
import com.aicoding.opsagent.core.dto.LogQueryRequest;
import com.aicoding.opsagent.core.dto.LogSearchResult;
import com.aicoding.opsagent.core.feign.LogFeignClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 工具一：检索日志（内部通过 OpenFeign 调 log-service）。
 *
 * <p>这是 Agent 循环里"获取事实证据"的那只手。整个类只干三件事：
 * <ol>
 *   <li>把大模型给的 JSON 参数变成 Feign 请求对象；</li>
 *   <li>发起远程调用（服务发现 + 负载均衡由 Feign/LoadBalancer/Nacos 负责）；</li>
 *   <li>把结构化返回值压缩成"给模型看的紧凑文本"（Observation）。</li>
 * </ol>
 *
 * <p><b>第 3 步为什么重要？</b>
 * log-service 返回的是一坨 JSON（带上 traceId、logger、thread 等字段）。
 * 如果原样塞进提示词，10 条日志就能吃掉几千 token，而且模型要在噪声里找重点。
 * 所以这里按"时间 [级别] (线程) 类名 - 正文"的格式重排，并做长度截断 ——
 * <b>工具返回给模型的内容需要为人（模型）做适配，这是 Agent 工程和普通接口开发的差别。</b>
 */
@Component
public class SearchLogsTool implements OpsTool {

    /** 最多回灌给模型多少条日志。日志是"证据"，3~15 条足够定位问题，再多大模型也读不完 */
    private static final int MAX_LOG_LINES = 15;

    /** 单条日志正文最大长度，防止一条超长异常堆栈吃掉整个上下文 */
    private static final int MAX_MESSAGE_LENGTH = 220;

    private final LogFeignClient logFeignClient;
    private final ObjectMapper objectMapper;

    public SearchLogsTool(LogFeignClient logFeignClient, ObjectMapper objectMapper) {
        this.logFeignClient = logFeignClient;
        this.objectMapper = objectMapper;
    }

    @Override
    public String name() {
        return "search_logs";
    }

    @Override
    public String description() {
        return "检索被监控业务（短链接系统）的日志。当需要知道'最近发生了什么错误/异常'"
                + "或需要为诊断结论找证据时使用。可按服务名、日志级别、关键字和最近时间窗口过滤。"
                + "建议先用 level=ERROR 看最严重的问题，再用 level=WARN 看有没有更早的线索。";
    }

    @Override
    public String inputExample() {
        return "{\"serviceName\":\"shortlink-service\",\"level\":\"ERROR\",\"minutes\":5,\"limit\":10}";
    }

    @Override
    public String inputSchema() {
        return """
                {
                  "type": "object",
                  "properties": {
                    "serviceName": {"type": "string", "description": "被监控的服务名，默认 shortlink-service"},
                    "level": {"type": "string", "enum": ["ERROR", "WARN", "INFO", "DEBUG"], "description": "日志级别；不传表示不过滤"},
                    "keyword": {"type": "string", "description": "按日志正文关键字过滤，可选"},
                    "minutes": {"type": "integer", "description": "最近多少分钟，默认 5"},
                    "limit": {"type": "integer", "description": "最多返回多少条，默认 10"}
                  }
                }
                """;
    }

    @Override
    public String execute(String actionInput) {
        LogQueryRequest request = parseRequest(actionInput);
        // ★ 这一行就是"工具调用 -> 微服务远程调用"的连接点：
        //   Feign 动态代理 -> LoadBalancer 选实例 -> 真实 HTTP 打到 log-service
        LogSearchResult result = logFeignClient.search(request);
        return format(result);
    }

    /**
     * 手工把 JSON 映射成请求对象，而不是直接用 {@code readValue(actionInput, LogQueryRequest.class)}。
     * 原因：大模型给的参数不稳定 —— 可能少字段、可能把数字写成字符串（"minutes":"5"）。
     * 逐个字段取值并给默认值，比整体反序列化更抗造，出问题也能给出可读的错误提示。
     */
    private LogQueryRequest parseRequest(String actionInput) {
        try {
            JsonNode node = (actionInput == null || actionInput.isBlank())
                    ? objectMapper.createObjectNode()
                    : objectMapper.readTree(actionInput);

            return new LogQueryRequest(
                    text(node, "serviceName", "shortlink-service"),  // 默认查被监控的短链接服务
                    text(node, "level", null),                       // 不传级别 = 不过滤
                    text(node, "keyword", null),
                    integer(node, "minutes", 5),                     // 默认最近 5 分钟
                    integer(node, "limit", 10));
        } catch (Exception e) {
            // 参数解析失败也返回文本，交给大模型看：它会知道该按什么格式重发
            throw new IllegalArgumentException(
                    "入参不是合法 JSON。期望格式：" + inputExample() + "，实际收到：" + actionInput);
        }
    }

    /** 把 log-service 的结构化返回压成给模型读的紧凑文本 */
    private String format(LogSearchResult result) {
        StringBuilder sb = new StringBuilder();
        sb.append("【日志检索结果】\n")
                .append("服务=").append(result.serviceName())
                .append(" | 时间窗口=").append(result.windowStart()).append(" ~ ").append(result.windowEnd())
                .append(" | 命中=").append(result.total()).append(" 条")
                .append(" | 检索耗时=").append(result.tookMs()).append("ms\n");

        List<LogEntry> logs = result.logs();
        if (logs == null || logs.isEmpty()) {
            // 没查到的时候，把 log-service 给出的引导语原样转给模型，
            // 让它知道"下一步该放宽时间还是换关键字"，而不是原地重试
            sb.append("没有命中任何日志。");
            if (result.tip() != null) {
                sb.append("\n提示：").append(result.tip());
            }
            return sb.toString();
        }

        int count = Math.min(logs.size(), MAX_LOG_LINES);
        for (int i = 0; i < count; i++) {
            LogEntry log = logs.get(i);
            sb.append(i + 1).append(". ")
                    .append(log.timestamp()).append(" [").append(log.level()).append("] ")
                    .append('(').append(log.thread()).append(") ")
                    .append(log.logger()).append("\n   ")
                    .append(truncate(log.message(), MAX_MESSAGE_LENGTH))
                    .append('\n');
        }
        if (logs.size() > count) {
            sb.append("（仅显示前 ").append(count).append(" 条，共 ")
                    .append(logs.size()).append(" 条；如需更多请缩小 level 或 keyword 范围）\n");
        }
        return sb.toString();
    }

    private String text(JsonNode node, String field, String defaultValue) {
        JsonNode value = node.get(field);
        return (value == null || value.isNull() || value.asText().isBlank()) ? defaultValue : value.asText();
    }

    private Integer integer(JsonNode node, String field, Integer defaultValue) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return defaultValue;
        }
        return value.isNumber() ? value.asInt() : Integer.parseInt(value.asText().trim());
    }

    private String truncate(String text, int maxLength) {
        if (text == null) {
            return "";
        }
        return text.length() <= maxLength ? text : text.substring(0, maxLength) + "…(截断)";
    }
}
