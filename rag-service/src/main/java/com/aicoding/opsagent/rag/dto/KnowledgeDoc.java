package com.aicoding.opsagent.rag.dto;

/**
 * 一条运维知识文档（检索结果）。
 *
 * <p>字段按"运维排障文档"的标准结构拆分，而不是一大坨正文。原因：
 * Agent 最终要写诊断报告，把 现象/根因/解决方案 分开喂给模型，
 * 它归纳"根因是什么、建议怎么做"的准确率明显高于喂一整篇 Markdown。
 *
 * @param id       文档 ID
 * @param title    故障标题，如"数据库连接池耗尽（HikariPool Connection is not available）"
 * @param category 分类：数据库 / 缓存 / 应用 / JVM
 * @param keywords 该文档的检索关键词（逗号分隔），也是打分的加权字段
 * @param symptom  故障现象：运维/监控上能看到什么
 * @param cause    根因分析
 * @param solution 解决方案与处置步骤
 * @param score    相关度得分（本次检索算出来的，方便排查"为什么这篇排第一"）
 * @param snippet  命中片段：关键词在正文中出现位置的前后文，作为"命中了什么"的证据
 */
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
