package com.aicoding.opsagent.core.dto;

/** 知识库检索请求（与 rag-service 的 JSON 契约一致） */
public record KnowledgeQueryRequest(
        String query,
        String category,
        Integer limit
) {
}
