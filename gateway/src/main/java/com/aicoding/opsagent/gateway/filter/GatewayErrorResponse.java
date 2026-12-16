package com.aicoding.opsagent.gateway.filter;

import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

/**
 * 网关统一错误响应：结构与下游 agent-core 的 ApiError 一致。
 *
 * <pre>
 * {"code":"UNAUTHORIZED","message":"...","traceId":"...","timestamp":"..."}
 * </pre>
 *
 * <p>错误体里的 traceId 来自 TraceIdFilter（order -110，比限流 -100 / 鉴权 -90 更早），
 * 所以即使请求在鉴权/限流就被拒绝，也能拿 traceId 去日志里定位。
 */
final class GatewayErrorResponse {

    private GatewayErrorResponse() {
    }

    static Mono<Void> write(ServerWebExchange exchange, HttpStatus status, String code, String message) {
        String traceId = exchange.getRequest().getHeaders().getFirst(TraceIdFilter.TRACE_ID_HEADER);
        if (traceId == null) {
            traceId = exchange.getResponse().getHeaders().getFirst(TraceIdFilter.TRACE_ID_HEADER);
        }
        String escapedMessage = message.replace("\\", "\\\\").replace("\"", "\\\"");
        String tracePart = traceId == null ? "null" : "\"" + traceId + "\"";
        String body = "{\"code\":\"" + code + "\",\"message\":\"" + escapedMessage
                + "\",\"traceId\":" + tracePart + ",\"timestamp\":\"" + Instant.now() + "\"}";
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        DataBuffer buffer = response.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(buffer));
    }
}
