package com.aicoding.opsagent.gateway.filter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.UUID;

/**
 * 链路追踪入口：为每个请求准备一个 TraceId。
 *
 * <p>如果调用方已经带了 {@code X-Trace-Id} 就沿用它（方便上游系统把整条链路串起来），
 * 否则由网关生成一个 16 位短 ID。TraceId 会同时写到两个地方：
 * <ul>
 *   <li>转发给下游的请求头：下游的 Servlet Filter 会把它放进 MDC，日志里就能打出来；</li>
 *   <li>返回给调用方的响应头：排查问题时拿着它去各服务日志里 grep 即可。</li>
 * </ul>
 *
 * <p>排在最前面（-110，比限流的 -100 还早），所以被限流/鉴权拒绝的 429、401
 * 响应也带 TraceId——很多线上问题恰恰是"为什么我被拒了"。
 *
 * <p>注意：WebFlux 的线程会来回切换，这里不用 MDC（Servlet 线程模型才适合 MDC），
 * 网关自身日志里直接打印 traceId，下游服务由各自的 Servlet Filter 写入 MDC。
 */
@Component
public class TraceIdFilter implements GlobalFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(TraceIdFilter.class);

    public static final String TRACE_ID_HEADER = "X-Trace-Id";

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String traceId = exchange.getRequest().getHeaders().getFirst(TRACE_ID_HEADER);
        if (traceId == null || traceId.isBlank()) {
            traceId = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        }
        String finalTraceId = traceId.trim();

        ServerHttpRequest request = exchange.getRequest().mutate()
                .header(TRACE_ID_HEADER, finalTraceId)
                .build();
        // 先写响应头再放行，即使后面某个过滤器直接返回 401/429，响应里也有 TraceId
        exchange.getResponse().getHeaders().set(TRACE_ID_HEADER, finalTraceId);

        log.info("TraceId={} {} {}", finalTraceId,
                exchange.getRequest().getMethod(), exchange.getRequest().getURI().getPath());
        return chain.filter(exchange.mutate().request(request).build());
    }

    @Override
    public int getOrder() {
        return -110;
    }
}
