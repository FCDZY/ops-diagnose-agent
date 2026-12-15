package com.aicoding.opsagent.gateway.filter;

import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class GatewayFiltersTest {

    private static MockServerWebExchange post(String path) {
        return MockServerWebExchange.from(MockServerHttpRequest.post(path).build());
    }

    private static GatewayFilterChain countingChain(AtomicInteger counter) {
        return exchange -> {
            counter.incrementAndGet();
            return Mono.empty();
        };
    }

    @Test
    void missingTokenReturns401() {
        TokenAuthFilter filter = new TokenAuthFilter(true, "demo-token-123", "/actuator");
        MockServerWebExchange exchange = post("/api/agent/diagnose");
        AtomicInteger invoked = new AtomicInteger();

        filter.filter(exchange, countingChain(invoked)).block();

        assertThat(invoked).hasValue(0);
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void acceptsBearerToken() {
        TokenAuthFilter filter = new TokenAuthFilter(true, "demo-token-123", "/actuator");
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest
                .post("/api/agent/diagnose")
                .header("Authorization", "Bearer demo-token-123")
                .build());
        AtomicInteger invoked = new AtomicInteger();

        filter.filter(exchange, countingChain(invoked)).block();

        assertThat(invoked).hasValue(1);
        assertThat(exchange.getResponse().getStatusCode()).isNotEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void acceptsQueryTokenForSse() {
        TokenAuthFilter filter = new TokenAuthFilter(true, "demo-token-123", "/actuator");
        MockServerWebExchange exchange = post("/api/agent/diagnose/stream?token=demo-token-123");
        AtomicInteger invoked = new AtomicInteger();

        filter.filter(exchange, countingChain(invoked)).block();

        assertThat(invoked).hasValue(1);
    }

    @Test
    void passesOptionsAndWhitelistedHealthCheck() {
        TokenAuthFilter filter = new TokenAuthFilter(true, "demo-token-123", "/actuator");
        AtomicInteger invoked = new AtomicInteger();

        MockServerWebExchange preflight = MockServerWebExchange.from(
                MockServerHttpRequest.options("/api/agent/diagnose").build());
        filter.filter(preflight, countingChain(invoked)).block();

        MockServerWebExchange health = MockServerWebExchange.from(
                MockServerHttpRequest.get("/actuator/health").build());
        filter.filter(health, countingChain(invoked)).block();

        assertThat(invoked).hasValue(2);
    }

    @Test
    void rateLimiterRejectsAfterBurstCapacity() {
        RateLimitFilter filter = new RateLimitFilter(true, 0.0001, 2.0);
        AtomicInteger invoked = new AtomicInteger();
        GatewayFilterChain chain = countingChain(invoked);

        for (int i = 0; i < 2; i++) {
            MockServerWebExchange exchange = post("/api/agent/diagnose");
            filter.filter(exchange, chain).block();
            assertThat(exchange.getResponse().getStatusCode()).isNotEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        }

        MockServerWebExchange third = post("/api/agent/diagnose");
        filter.filter(third, chain).block();

        assertThat(invoked).hasValue(2);
        assertThat(third.getResponse().getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(third.getResponse().getHeaders().getFirst("Retry-After")).isEqualTo("1");
    }
}
