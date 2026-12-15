package com.aicoding.opsagent.core.config;

import feign.RequestInterceptor;
import org.slf4j.MDC;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Feign 调用时自动把当前日志 MDC 里的 TraceId 放进请求头。
 *
 * <p>一次诊断的链路是：网关 → agent-core → (Feign) log-service / rag-service。
 * 如果只在网关和服务入口打 TraceId，中间这一跳的请求头里没有它，
 * 下游服务就会各自生成新的 TraceId，链路就断了。
 * 这个拦截器负责把 TraceId 续传下去。
 */
@Configuration
public class FeignTraceConfig {

    private static final String TRACE_ID_HEADER = "X-Trace-Id";

    @Bean
    public RequestInterceptor traceIdRequestInterceptor() {
        return template -> {
            String traceId = MDC.get("traceId");
            if (traceId != null && !traceId.isBlank()) {
                template.header(TRACE_ID_HEADER, traceId);
            }
        };
    }
}
