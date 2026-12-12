package com.aicoding.opsagent.core.dto;

/** 一条运维知识文档（与 rag-service 的 KnowledgeDoc JSON 字段一一对应） */
public record KnowledgeDoc(
        long id,
        String title,
        String category,
        String keywords,
        String symptom,
        String cause,
        String solution,
        int score,
        String snippet
) {
}
