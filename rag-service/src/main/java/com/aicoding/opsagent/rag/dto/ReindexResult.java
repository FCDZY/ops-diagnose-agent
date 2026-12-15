package com.aicoding.opsagent.rag.dto;

/**
 * 向量索引重建结果（POST /api/rag/reindex 的响应）。
 *
 * @param indexed              成功写入向量库的文档数
 * @param tookMs               重建耗时（含 Embedding API 调用）
 * @param vectorStoreAvailable 当前环境是否具备向量能力（H2 演示为 false）
 */
public record ReindexResult(int indexed, long tookMs, boolean vectorStoreAvailable) {
}
