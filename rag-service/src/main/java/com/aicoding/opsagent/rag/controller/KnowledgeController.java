package com.aicoding.opsagent.rag.controller;

import com.aicoding.opsagent.rag.dto.KnowledgeQueryRequest;
import com.aicoding.opsagent.rag.dto.KnowledgeImportRequest;
import com.aicoding.opsagent.rag.dto.KnowledgeImportResult;
import com.aicoding.opsagent.rag.dto.KnowledgeSearchResult;
import com.aicoding.opsagent.rag.dto.ReindexResult;
import com.aicoding.opsagent.rag.service.KnowledgeImportService;
import com.aicoding.opsagent.rag.service.KnowledgeSearchService;
import com.aicoding.opsagent.rag.service.KnowledgeVectorService;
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
 *   "limit": 3,                    // 可选，默认 3，最大 5
 *   "mode": "keyword"              // 可选：keyword（默认）/ vector / hybrid
 * }
 *
 * 响应：
 * {
 *   "query": "数据库连接池 超时",
 *   "mode": "keyword",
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
    private final KnowledgeVectorService knowledgeVectorService;
    private final KnowledgeImportService knowledgeImportService;

    public KnowledgeController(KnowledgeSearchService knowledgeSearchService,
                               KnowledgeVectorService knowledgeVectorService,
                               KnowledgeImportService knowledgeImportService) {
        this.knowledgeSearchService = knowledgeSearchService;
        this.knowledgeVectorService = knowledgeVectorService;
        this.knowledgeImportService = knowledgeImportService;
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
        log.info("收到知识库检索请求: query={}, category={}, limit={}, mode={}",
                request == null ? null : request.query(),
                request == null ? null : request.category(),
                request == null ? null : request.limit(),
                request == null ? null : request.mode());

        KnowledgeSearchResult result = knowledgeSearchService.search(request);

        log.info("知识库检索完成: mode={}, matchedTerms={}, 命中文档={} 篇, 耗时={}ms, 得分={}",
                result.mode(), result.matchedTerms(), result.total(), result.tookMs(),
                result.docs().stream().map(doc -> doc.id() + ":" + doc.score()).toList());
        return result;
    }

    /**
     * 重建向量索引（P2 演示用：改完 data.sql 后调一次即可，不用重启服务）。
     * H2 演示 profile 下没有 VectorStore，返回 indexed=0 且 vectorStoreAvailable=false。
     */
    @PostMapping("/reindex")
    public ReindexResult reindex() {
        long begin = System.currentTimeMillis();
        int indexed = knowledgeVectorService.reindex();
        long tookMs = System.currentTimeMillis() - begin;
        log.info("向量索引重建完成: indexed={}, tookMs={}", indexed, tookMs);
        return new ReindexResult(indexed, tookMs, knowledgeVectorService.available());
    }

    /** 导入单篇结构化文档（title/category/keywords/symptom/cause/solution），并重建向量索引。 */
    @PostMapping("/documents")
    public KnowledgeImportResult importDocument(@RequestBody(required = false) KnowledgeImportRequest request) {
        log.info("收到知识文档导入请求: title={}", request == null ? null : request.title());
        KnowledgeImportResult result = knowledgeImportService.importDocument(request);
        log.info("知识文档导入完成: imported={}, skipped={}, indexedDocs={}, tookMs={}",
                result.imported(), result.skipped(), result.indexedDocs(), result.tookMs());
        return result;
    }

    /** 批量导入目录下的 Markdown 手册（配置项 ops-agent.rag.import-dir），并重建向量索引。 */
    @PostMapping("/import")
    public KnowledgeImportResult importDirectory() {
        KnowledgeImportResult result = knowledgeImportService.importFromDirectory();
        log.info("知识库目录导入完成: imported={}, skipped={}, indexedDocs={}, tookMs={}",
                result.imported(), result.skipped(), result.indexedDocs(), result.tookMs());
        return result;
    }
}
