package com.aicoding.opsagent.rag.service;

import com.aicoding.opsagent.rag.repository.KnowledgeRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 向量检索（P2）：把知识文档 embed 成向量存进 Redis Stack，查询时做语义相似度检索。
 *
 * <p>为什么用 Spring AI 的 {@link VectorStore} 抽象，而不是自己写 Redis 命令？
 * <ul>
 *   <li>检索侧代码只依赖 {@code VectorStore} 接口（add / similaritySearch），
 *       以后把 Redis Stack 换成 Milvus、PgVector 只改依赖和配置，业务代码不动 ——
 *       这就是"面向接口编程"在 AI 工程里的实际收益；</li>
 *   <li>索引创建、HNSW 参数、KNN 查询语句都由 Spring AI 封装，省掉一大坨 Jedis 样板代码。</li>
 * </ul>
 *
 * <p>和关键词检索的分工：
 * <ul>
 *   <li><b>关键词</b>：靠术语精确命中（HikariPool、Full GC），强项是"字面一致"，弱项是"换个说法就查不到"；</li>
 *   <li><b>向量</b>：靠语义相似（"缓存雪崩把库打垮" ≈ "Redis 击穿拖垮数据库"），强项是泛化，弱项是对专有名词不敏感；</li>
 *   <li><b>混合</b>：两路召回用 RRF 融合，取长补短（见 KnowledgeSearchService）。</li>
 * </ul>
 *
 * <p>降级设计：H2 演示 profile 或没配 Embedding key 时，Spring 不会创建 {@code VectorStore} Bean。
 * 这里用 {@link ObjectProvider} 拿 Bean（拿不到返回 null），上层自动回退到关键词检索 ——
 * "clone 下来就能跑"的承诺不会被向量库破坏。
 */
@Service
public class KnowledgeVectorService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeVectorService.class);

    /** 一条向量命中：文档 id + 相似度（0~1，越大越相似） */
    public record VectorHit(long docId, double similarity) {
    }

    private final ObjectProvider<VectorStore> vectorStoreProvider;
    private final KnowledgeRepository knowledgeRepository;
    private final boolean autoIndex;

    public KnowledgeVectorService(ObjectProvider<VectorStore> vectorStoreProvider,
                                  KnowledgeRepository knowledgeRepository,
                                  @Value("${ops-agent.rag.vector-auto-index:true}") boolean autoIndex) {
        this.vectorStoreProvider = vectorStoreProvider;
        this.knowledgeRepository = knowledgeRepository;
        this.autoIndex = autoIndex;
    }

    /** 向量能力是否可用（只有 Embedding 模型 Bean 存在时 VectorStore 才会被自动装配） */
    public boolean available() {
        return vectorStoreProvider.getIfAvailable() != null;
    }

    /**
     * 启动时自动重建索引：把 MySQL 里的文档全部 embed 一次写进 Redis。
     *
     * <p>演示库只有 6 篇文档，启动多花几百毫秒换"随时能查"很划算。
     * 真实场景应该做成"文档新增/修改时增量同步"（或定时任务），
     * 否则每次发布都把所有文档重新 embed 一遍，既浪费调用费又拖慢启动。
     */
    @Order(Ordered.LOWEST_PRECEDENCE)
    @EventListener(ApplicationReadyEvent.class)
    public void autoIndexOnStartup() {
        if (!autoIndex) {
            return;
        }
        try {
            int n = reindex();
            if (n > 0) {
                log.info("向量索引自动重建完成：{} 篇文档", n);
            }
        } catch (Exception e) {
            // 索引失败不能影响服务启动：关键词检索仍然可用
            log.warn("向量索引自动重建失败（不影响关键词检索）：{}", e.getMessage());
        }
    }

    /**
     * 全量重建：读 MySQL 全部文档 -> embed -> 写入 Redis 向量库。
     *
     * <p>用文档 id 作为向量 key，Redis 的 JSON SET 同 key 是覆盖，所以重复执行是幂等的。
     *
     * @return 写入的文档数；向量能力不可用时返回 0
     */
    public int reindex() {
        VectorStore vectorStore = vectorStoreProvider.getIfAvailable();
        if (vectorStore == null) {
            log.info("未创建 VectorStore Bean（H2 演示或未配置 Embedding），跳过向量索引");
            return 0;
        }
        List<KnowledgeRepository.KnowledgeRow> rows = knowledgeRepository.findAll();
        if (rows.isEmpty()) {
            return 0;
        }
        vectorStore.add(rows.stream().map(this::toDocument).toList());
        return rows.size();
    }

    /**
     * 语义检索：返回按相似度倒序的文档 id + 分数。
     *
     * @param query 用户原句（向量检索不需要先分词，整句直接 embed）
     * @param topK  取最相似的前 K 篇
     */
    public List<VectorHit> search(String query, int topK) {
        VectorStore vectorStore = vectorStoreProvider.getIfAvailable();
        if (vectorStore == null || query == null || query.isBlank()) {
            return List.of();
        }
        SearchRequest request = SearchRequest.builder()
                .query(query)
                .topK(Math.max(topK, 1))
                // 阈值 0：演示库只有 6 篇，宁可多召回再由上层截断，也避免刚过阈值就漏掉
                .similarityThreshold(0.0)
                .build();
        List<Document> docs = vectorStore.similaritySearch(request);
        if (docs == null || docs.isEmpty()) {
            return List.of();
        }
        List<VectorHit> hits = new ArrayList<>();
        for (Document doc : docs) {
            Long id = parseDocId(doc.getId());
            if (id == null) {
                continue;
            }
            double similarity = doc.getScore() == null ? 0.0 : doc.getScore();
            hits.add(new VectorHit(id, similarity));
        }
        return hits;
    }

    /**
     * 文档 -> Spring AI Document。
     * 正文拼接成"标题 + 关键词 + 现象 + 根因 + 方案"：embedding 模型吃的是整段文本，
     * 把结构化字段拼进去，比只 embed 标题或某个字段召回更稳。
     * metadata 带上 docId/title/category，方便返回时回查 MySQL、也方便以后按分类过滤。
     */
    private Document toDocument(KnowledgeRepository.KnowledgeRow row) {
        String text = row.title()
                + "\n关键词：" + row.keywords()
                + "\n现象：" + row.symptom()
                + "\n根因：" + row.cause()
                + "\n处置：" + row.solution();
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("docId", row.id());
        metadata.put("title", row.title());
        metadata.put("category", row.category());
        return new Document(String.valueOf(row.id()), text, metadata);
    }

    private Long parseDocId(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(id.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
