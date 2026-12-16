package com.aicoding.opsagent.core.tool;

import com.aicoding.opsagent.core.agent.OpsTool;
import com.aicoding.opsagent.core.dto.KnowledgeDoc;
import com.aicoding.opsagent.core.dto.KnowledgeQueryRequest;
import com.aicoding.opsagent.core.dto.KnowledgeSearchResult;
import com.aicoding.opsagent.core.feign.RagFeignClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 工具二：检索运维知识库（内部通过 OpenFeign 调 rag-service）。
 *
 * <p>这是 Agent 循环里"获取处置经验"的那只手。
 * 日志工具回答的是"现在发生了什么"，知识库工具回答的是"这类问题历史上怎么处理"。
 * 一个好的诊断报告必须两者结合：现象来自日志，根因判断和处置步骤来自知识库。
 *
 * <p>分工上也很有意思：大模型负责"把日志现象翻译成检索关键词"，
 * 知识库负责"给出标准处置方案"，最后由大模型汇总成报告 ——
 * 这就是 RAG（检索增强生成）在 Agent 里的典型落法。
 */
@Component
public class SearchKnowledgeTool implements OpsTool {

    /** 最多回灌几篇文档。知识文档正文很长，3 篇已经足够支撑一份报告 */
    private static final int MAX_DOCS = 3;

    private static final int MAX_SYMPTOM_LENGTH = 200;
    private static final int MAX_CAUSE_LENGTH = 300;
    private static final int MAX_SOLUTION_LENGTH = 500;

    private final RagFeignClient ragFeignClient;
    private final ObjectMapper objectMapper;

    public SearchKnowledgeTool(RagFeignClient ragFeignClient, ObjectMapper objectMapper) {
        this.ragFeignClient = ragFeignClient;
        this.objectMapper = objectMapper;
    }

    @Override
    public String name() {
        return "search_knowledge";
    }

    @Override
    public String description() {
        return "检索运维知识库，获取已知故障的标准处置方案（故障现象、根因分析、解决步骤）。"
                + "当已经从日志里看出异常现象、需要判断根因和给出处理建议时使用。"
                + "查询词请用简短的故障术语，多个词用空格分隔，例如：连接池 超时、Redis 超时、Full GC。";
    }

    @Override
    public String inputExample() {
        return "{\"query\":\"连接池 超时\",\"limit\":3}";
    }

    @Override
    public String inputSchema() {
        return """
                {
                  "type": "object",
                  "properties": {
        "query": {"type": "string", "description": "故障关键词，多个词用空格分隔，例如：连接池 超时"},
                    "category": {"type": "string", "description": "知识库分类，可选，例如：数据库、缓存、应用、JVM"},
                    "limit": {"type": "integer", "description": "最多返回几篇文档，默认 3"}
                  },
                  "required": ["query"]
                }
                """;
    }

    @Override
    public String execute(String actionInput) {
        KnowledgeQueryRequest request = parseRequest(actionInput);
        // ★ 又一次 Feign 远程调用：这次打到 rag-service
        KnowledgeSearchResult result = ragFeignClient.search(request);
        return format(result);
    }

    private KnowledgeQueryRequest parseRequest(String actionInput) {
        try {
            JsonNode node = (actionInput == null || actionInput.isBlank())
                    ? objectMapper.createObjectNode()
                    : objectMapper.readTree(actionInput);

            JsonNode queryNode = node.get("query");
            if (queryNode == null || queryNode.isNull() || queryNode.asText().isBlank()) {
                throw new IllegalArgumentException("缺少必填参数 query");
            }
            JsonNode categoryNode = node.get("category");
            JsonNode limitNode = node.get("limit");

            return new KnowledgeQueryRequest(
                    queryNode.asText(),
                    (categoryNode == null || categoryNode.isNull()) ? null : categoryNode.asText(),
                    (limitNode == null || limitNode.isNull()) ? MAX_DOCS : limitNode.asInt(MAX_DOCS));
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException(
                    "入参不是合法 JSON。期望格式：" + inputExample() + "，实际收到：" + actionInput);
        }
    }

    /** 把知识文档压成给模型读的文本：保留 现象/根因/方案 三段结构，各做长度截断 */
    private String format(KnowledgeSearchResult result) {
        StringBuilder sb = new StringBuilder();
        sb.append("【知识库检索结果】命中 ").append(result.total()).append(" 篇")
                .append(" | 检索词=").append(result.matchedTerms())
                .append(" | 耗时=").append(result.tookMs()).append("ms\n\n");

        List<KnowledgeDoc> docs = result.docs();
        if (docs == null || docs.isEmpty()) {
            sb.append("没有匹配的知识文档。");
            if (result.tip() != null) {
                sb.append("\n提示：").append(result.tip());
            }
            return sb.toString();
        }

        int count = Math.min(docs.size(), MAX_DOCS);
        for (int i = 0; i < count; i++) {
            KnowledgeDoc doc = docs.get(i);
            sb.append("--- 文档 #").append(i + 1)
                    .append("（相关度 ").append(doc.score()).append("）《").append(doc.title()).append("》")
                    .append(" 分类: ").append(doc.category()).append('\n');
            if (doc.snippet() != null && !doc.snippet().isBlank()) {
                sb.append("命中片段: ").append(doc.snippet()).append('\n');
            }
            sb.append("故障现象: ").append(truncate(doc.symptom(), MAX_SYMPTOM_LENGTH)).append('\n')
                    .append("根因分析: ").append(truncate(doc.cause(), MAX_CAUSE_LENGTH)).append('\n')
                    .append("解决方案: ").append(truncate(doc.solution(), MAX_SOLUTION_LENGTH)).append('\n')
                    .append('\n');
        }
        return sb.toString();
    }

    private String truncate(String text, int maxLength) {
        if (text == null) {
            return "";
        }
        return text.length() <= maxLength ? text : text.substring(0, maxLength) + "…(截断)";
    }
}
