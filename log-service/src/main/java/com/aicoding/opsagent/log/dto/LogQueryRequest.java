package com.aicoding.opsagent.log.dto;

import java.time.LocalDateTime;

/**
 * 日志检索请求。
 *
 * <p>用 Java 21 的 record 定义：不可变、自带构造/getter/equals/toString，
 * 省掉 Lombok 依赖和一堆 getter/setter 样板代码（Jackson 原生支持 record 反序列化）。
 *
 * <p><b>为什么要有 minutes 这个字段？</b>
 * 本接口的调用方是"大模型驱动的 Agent"。如果只提供 startTime/endTime，
 * 模型必须自己推理"现在几点、5 分钟前是几点"，极易算错甚至编造时间。
 * 所以在契约里给出 minutes（最近 N 分钟）这种"语义化入参"，
 * 让服务端来做时间计算 —— 这是把 LLM 从"它不擅长的事情"里摘出来，
 * 也是 Agent 工具设计里非常关键的一条经验。
 *
 * @param serviceName 服务名，如 shortlink-service；为空表示不限制服务
 * @param level       日志级别过滤，ERROR / WARN / INFO，忽略大小写；为空表示不过滤
 * @param keyword     关键字，对 message 做包含匹配（忽略大小写）；为空表示不过滤
 * @param minutes     查询最近 N 分钟，与 startTime/endTime 二选一，默认 10
 * @param startTime   显式起始时间（ISO-8601，如 2026-10-13T12:00:00），优先级高于 minutes
 * @param endTime     显式结束时间（ISO-8601），为空则取当前时间
 * @param limit       最多返回条数，默认 50，服务端强限制最大 200（防止一次把上下文塞爆）
 */
public record LogQueryRequest(
        String serviceName,
        String level,
        String keyword,
        Integer minutes,
        LocalDateTime startTime,
        LocalDateTime endTime,
        Integer limit
) {
}
