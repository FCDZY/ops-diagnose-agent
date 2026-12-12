package com.aicoding.opsagent.core.dto;

import java.util.List;

/** 知识库检索结果 */
public record KnowledgeSearchResult(
        String query,
        List<String> matchedTerms,
        int total,
        long tookMs,
        String tip,
        List<KnowledgeDoc> docs
) {
}
