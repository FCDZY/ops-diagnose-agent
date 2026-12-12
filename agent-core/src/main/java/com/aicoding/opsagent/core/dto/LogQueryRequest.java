package com.aicoding.opsagent.core.dto;

/**
 * 日志检索请求 —— <b>agent-core 自己的一份契约副本</b>。
 *
 * <p>注意：这个类和 log-service 里的同名类是两个独立的类，只是 JSON 字段名一致。
 * 这是本项目刻意的取舍：
 * <ul>
 *   <li>好处：服务之间只靠 JSON 字段约定耦合，log-service 改字段不会导致 agent-core 编译不过，
 *       可以独立发布（微服务的"独立部署"要求）；</li>
 *   <li>代价：字段改了对不上，只有运行时才发现。生产项目一般用 Spring Cloud Contract
 *       或 OpenAPI 生成代码来保证契约一致。</li>
 *   <li>反面做法：抽一个 common 模块放共享 DTO —— 4 个服务全部编译期强耦合，
 *       改一个字段要一起发版，这就退化成"分布式单体"了，面试要能说出这个坑。</li>
 * </ul>
 *
 * <p>这里只保留大模型实际会填的字段（没有 startTime/endTime）：
 * 让模型去算绝对时间是灾难，工具层只暴露"最近 N 分钟"这种语义化参数。
 */
public record LogQueryRequest(
        String serviceName,
        String level,
        String keyword,
        Integer minutes,
        Integer limit
) {
}
