package com.aicoding.opsagent.rag.dto;

import java.util.List;

/**
 * 知识库检索结果。
 *
 * @param query         原始查询词
 * @param mode          实际生效的检索模式：keyword / vector / hybrid
 * @param matchedTerms  服务端实际用于检索并命中的词
 *                      （让 Agent 知道"我给的词被拆成了什么"，方便它下一轮换词）
 * @param total         命中并返回的文档数
 * @param tookMs        检索耗时
 * @param tip           没命中时的引导语（建议换什么词、知识库里有哪些分类/标题）
 * @param docs          命中的文档，按相关度得分倒序
 */
public record KnowledgeSearchResult(
        String query,
        String mode,
        List<String> matchedTerms,
        int total,
        long tookMs,
        String tip,
        List<KnowledgeDoc> docs
) {
}
