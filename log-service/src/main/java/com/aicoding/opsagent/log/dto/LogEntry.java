package com.aicoding.opsagent.log.dto;

/**
 * 单条日志（对应 ES 里的一个 document）。
 *
 * <p>字段照着 ELK 里常见的日志结构设计：
 * timestamp / level / serviceName / thread / logger / traceId / message。
 * traceId 是微服务链路追踪的关键字段（生产用 SkyWalking / Sleuth），
 * 有了它才能把一个请求在多个服务里的日志串起来。
 *
 * @param timestamp   时间戳字符串（yyyy-MM-dd HH:mm:ss.SSS）。
 *                    特意用字符串而不是 LocalDateTime：这些日志最终要拼进大模型的提示词里，
 *                    格式化的字符串模型读得更准，也省掉两端 JSON 时间格式不一致的坑。
 * @param level       日志级别：ERROR / WARN / INFO
 * @param serviceName 产生日志的服务名
 * @param thread      线程名，排查线程池打满、连接池等待时非常有用
 * @param logger      日志打印者的类名
 * @param traceId     链路追踪 ID
 * @param message     日志正文（异常堆栈/关键日志都在这里）
 */
public record LogEntry(
        String timestamp,
        String level,
        String serviceName,
        String thread,
        String logger,
        String traceId,
        String message
) {
}
