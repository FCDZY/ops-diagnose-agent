package com.aicoding.opsagent.rag.dto;

/**
 * 知识库检索请求。
 *
 * @param query    故障关键词，例如 "数据库连接池 超时" 或 "HikariPool Connection is not available"。
 *                 支持多个词，用空格/逗号分隔，服务端按词分别计分再累加。
 * @param category 可选，限定知识分类（数据库 / 缓存 / 应用 / JVM），为空表示全部分类。
 *                 分类过滤能让 Agent 在"已经确定是缓存问题"时缩小范围、提高精度。
 * @param limit    返回文档数，默认 3，服务端上限 5。
 *                 知识库文档很长，返回太多会把大模型上下文挤爆，默认值刻意给得小。
 * @param mode     检索模式：keyword（关键词，默认）/ vector（向量）/ hybrid（关键词 + 向量混合）。
 *                 P2 新增，不传即为 keyword，老调用方（agent-core 的 Feign）无感知。
 */
public record KnowledgeQueryRequest(
        String query,
        String category,
        Integer limit,
        String mode
) {
}
