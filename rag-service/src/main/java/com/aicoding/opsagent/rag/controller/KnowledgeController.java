package com.aicoding.opsagent.rag.controller;

import com.aicoding.opsagent.rag.dto.KnowledgeQueryRequest;
import com.aicoding.opsagent.rag.dto.KnowledgeSearchResult;
import com.aicoding.opsagent.rag.service.KnowledgeSearchService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 运维知识库检索接口（服务端一侧，供 agent-core 通过 Feign 调用）。
 *
 * <pre>
 * 请求：POST /api/rag/search
 * {
 *   "query": "数据库连接池 超时",   // 故障关键词，多个词用空格分隔
 *   "category": "数据库",           // 可选，限定分类：数据库/缓存/应用/JVM
 *   "limit": 3                     // 可选，默认 3，最大 5
 * }
 *
 * 响应：
 * {
 *   "query": "数据库连接池 超时",
 *   "matchedTerms": ["数据库连接池", "超时"],
 *   "total": 1,
 *   "tookMs": 3,
 *   "tip": null,
 *   "docs": [{
 *     "id": 1,
 *     "title": "数据库连接池耗尽（HikariPool Connection is not available）",
 *     "category": "数据库",
 *     "keywords": "HikariPool,...",
 *     "symptom": "……", "cause": "……", "solution": "……",
 *     "score": 12,
 *     "snippet": "…HikariPool-1 - Connection is not available…"
 *   }]
 * }
 * </pre>
 */
@RestController
@RequestMapping("/api/rag")
public class KnowledgeController {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeController.class);

    private final KnowledgeSearchService knowledgeSearchService;

    public KnowledgeController(KnowledgeSearchService knowledgeSearchService) {
        this.knowledgeSearchService = knowledgeSearchService;
    }

    /**
     * 按故障关键词检索运维知识库。
     *
     * <p>{@code required = false}：允许空 body。此时服务不会抛 400，
     * 而是返回一句"query 不能为空 + 知识库现有分类"的引导语 ——
     * 对 Agent 来说，一句能读懂的错误提示远比一个 400 状态码有用。
     */
    @PostMapping("/search")
    public KnowledgeSearchResult search(@RequestBody(required = false) KnowledgeQueryRequest request) {
        log.info("收到知识库检索请求: query={}, category={}, limit={}",
                request == null ? null : request.query(),
                request == null ? null : request.category(),
                request == null ? null : request.limit());

        KnowledgeSearchResult result = knowledgeSearchService.search(request);

        log.info("知识库检索完成: matchedTerms={}, 命中文档={} 篇, 耗时={}ms, 得分={}",
                result.matchedTerms(), result.total(), result.tookMs(),
                result.docs().stream().map(doc -> doc.id() + ":" + doc.score()).toList());
        return result;
    }
}
