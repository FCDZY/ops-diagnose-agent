package com.aicoding.opsagent.rag.dto;

/**
 * 知识文档导入请求（单篇运维手册 / 排障 runbook）。
 *
 * <p>字段与 ops_knowledge 表一一对应。以后接后台管理页面或文档中心，
 * 调用方只需要按这个结构提交即可；批量导入见 {@code POST /api/rag/import}。
 */
public record KnowledgeImportRequest(
        String title,
        String category,
        String keywords,
        String symptom,
        String cause,
        String solution
) {
}
