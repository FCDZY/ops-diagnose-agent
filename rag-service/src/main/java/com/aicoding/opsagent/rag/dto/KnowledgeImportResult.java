package com.aicoding.opsagent.rag.dto;

/**
 * 知识库导入结果。
 *
 * @param imported             成功写入 MySQL 的文档数
 * @param skipped              解析失败/内容不完整被跳过的文档数
 * @param indexedDocs          本次重建向量索引写入的文档数（无 Embedding 时为 0）
 * @param vectorStoreAvailable 当前是否具备向量检索能力
 * @param tookMs               整个导入 + 重建索引的耗时
 */
public record KnowledgeImportResult(
        int imported,
        int skipped,
        int indexedDocs,
        boolean vectorStoreAvailable,
        long tookMs
) {
}
