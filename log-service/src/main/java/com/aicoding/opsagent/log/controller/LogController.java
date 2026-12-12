package com.aicoding.opsagent.log.controller;

import com.aicoding.opsagent.log.dto.LogQueryRequest;
import com.aicoding.opsagent.log.dto.LogSearchResult;
import com.aicoding.opsagent.log.service.LogQueryService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 日志检索 HTTP 接口。
 *
 * <p><b>这就是给 agent-core 用的"Feign 接口"（服务端一侧）。</b>
 * 注意：Feign 只是一种 HTTP 客户端，服务提供方不需要任何 Feign 依赖，
 * 只要按下面的路径和 JSON 结构暴露 REST 接口即可。
 * agent-core 那边会写一个对应的 {@code @FeignClient(name = "log-service")} 接口来调用它。
 *
 * <pre>
 * 请求：POST /api/logs/search
 * {
 *   "serviceName": "shortlink-service",   // 可选，服务名
 *   "level": "ERROR",                     // 可选，ERROR/WARN/INFO
 *   "keyword": "HikariPool",              // 可选，正文关键字
 *   "minutes": 10,                        // 可选，最近 N 分钟（默认 10）
 *   "startTime": "2026-10-13T12:00:00",   // 可选，显式起始时间（ISO-8601），优先于 minutes
 *   "endTime": "2026-10-13T12:30:00",     // 可选，显式结束时间
 *   "limit": 50                           // 可选，默认 50，最大 200
 * }
 *
 * 响应：
 * {
 *   "serviceName": "shortlink-service",
 *   "windowStart": "2026-10-13 12:20:00",
 *   "windowEnd": "2026-10-13 12:30:00",
 *   "tookMs": 31,
 *   "total": 12,
 *   "tip": null,
 *   "logs": [ { "timestamp": "...", "level": "ERROR", "thread": "...", ... } ]
 * }
 * </pre>
 */
@RestController
@RequestMapping("/api/logs")
public class LogController {

    private static final Logger log = LoggerFactory.getLogger(LogController.class);

    private final LogQueryService logQueryService;

    public LogController(LogQueryService logQueryService) {
        this.logQueryService = logQueryService;
    }

    /**
     * 按服务名 + 时间范围检索日志。
     *
     * <p>{@code required = false}：允许调用方发空 body 或不发 body，
     * 此时按默认规则（最近 10 分钟、全部服务）查询。
     * Agent 在"先随便看一眼最近发生了什么"这一步会用到这种用法。
     */
    @PostMapping("/search")
    public LogSearchResult search(@RequestBody(required = false) LogQueryRequest request) {
        log.info("收到日志检索请求: serviceName={}, level={}, keyword={}, minutes={}, startTime={}, endTime={}, limit={}",
                request == null ? null : request.serviceName(),
                request == null ? null : request.level(),
                request == null ? null : request.keyword(),
                request == null ? null : request.minutes(),
                request == null ? null : request.startTime(),
                request == null ? null : request.endTime(),
                request == null ? null : request.limit());

        LogSearchResult result = logQueryService.search(request);

        // 打印结果摘要，联调时能直接在控制台看到"这次查到了几条、花了多久"
        log.info("日志检索完成: 窗口=[{} ~ {}], 命中={} 条, 耗时={}ms",
                result.windowStart(), result.windowEnd(), result.total(), result.tookMs());
        return result;
    }
}
