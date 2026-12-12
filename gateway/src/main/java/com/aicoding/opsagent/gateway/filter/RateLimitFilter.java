package com.aicoding.opsagent.gateway.filter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 简易限流过滤器 —— 内存令牌桶实现。
 *
 * <h3>为什么限流要放在网关？</h3>
 * 一是保护后端：agent-core 的每一次诊断都要真金白银调大模型 API，
 * 无限制的请求会直接把额度烧光；二是保护网关自身，恶意流量在入口就被挡掉。
 *
 * <h3>为什么不用 Gateway 官方的 RequestRateLimiter？</h3>
 * 官方那个基于 Redis + Lua 脚本，好处是<b>多实例共享同一个计数器</b>。
 * 本项目为了不引入 Redis，改成进程内令牌桶。必须清楚它的局限：
 * <pre>
 *   agent-gateway 部署 3 个实例时，每个实例都有自己的一份桶，
 *   实际放行流量 = 配置值 × 3，限流就不准了。
 * </pre>
 * 这是集群下限流的经典问题（叫"限流精度"）：要么用 Redis/Lua 做集中计数，
 * 要么用 Sentinel/网关集群流控做统一配额。演示项目用单机内存版，
 * 单实例下是完全准确的 —— <b>知道自己方案的边界在哪里，比方案本身更重要。</b>
 *
 * <h3>为什么用令牌桶而不是固定窗口计数？</h3>
 * 固定窗口（比如"每秒最多 5 个"）在窗口切换的瞬间会放过接近 2 倍的流量：
 * 第 1 秒的最后 0.1 秒来 5 个、第 2 秒的头 0.1 秒又来 5 个，瞬时 10 个全放行。
 * 令牌桶按时间连续补充令牌，天然平滑，还能通过"桶容量 &gt; 补充速率"支持合理的突发。
 */
@Component
public class RateLimitFilter implements GlobalFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);

    /** 桶数量的安全上限：key 是按"客户端标识 + 接口前缀"分的，正常不会这么多 */
    private static final int MAX_BUCKETS = 5000;

    private final boolean enabled;
    private final double replenishPerSecond;
    private final double burstCapacity;

    /** key = 客户端标识 + 接口前缀，value = 该客户端在该接口上的令牌桶 */
    private final Map<String, TokenBucket> buckets = new ConcurrentHashMap<>();

    public RateLimitFilter(@Value("${ops-gateway.rate-limit.enabled:true}") boolean enabled,
                           @Value("${ops-gateway.rate-limit.permits-per-second:5}") double replenishPerSecond,
                           @Value("${ops-gateway.rate-limit.burst-capacity:10}") double burstCapacity) {
        this.enabled = enabled;
        this.replenishPerSecond = replenishPerSecond;
        this.burstCapacity = burstCapacity;
        log.info("限流初始化: enabled={}, 每秒补充={} 个令牌, 桶容量={}", enabled, replenishPerSecond, burstCapacity);
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        if (!enabled) {
            return chain.filter(exchange);
        }

        ServerHttpRequest request = exchange.getRequest();
        String key = buildKey(request);

        // 防内存无限增长：超过上限就整体清空重建。
        // 这会让所有客户端的桶回到满状态（相当于短暂放开限流），
        // 属于"宁可放宽也不能 OOM"的取舍；生产用 Redis 就没这个问题（key 自带过期）。
        if (buckets.size() > MAX_BUCKETS) {
            log.warn("令牌桶数量超过 {}，执行清空重建", MAX_BUCKETS);
            buckets.clear();
        }

        TokenBucket bucket = buckets.computeIfAbsent(key, k -> new TokenBucket(burstCapacity, replenishPerSecond));

        if (bucket.tryAcquire()) {
            return chain.filter(exchange);
        }

        log.warn("触发限流: key={}, 路径={}", key, request.getURI().getPath());
        return tooManyRequests(exchange);
    }

    /**
     * 限流维度 = 客户端标识 + 接口前缀。
     *
     * <p>为什么按接口前缀分桶？因为不同接口的"贵"程度差了几个数量级：
     * /api/agent/diagnose 一次要调好几轮大模型（贵），/api/logs/search 只是内存查询（便宜）。
     * 如果共用一个桶，用户狂刷日志接口就会把诊断接口的额度占光 —— 这叫"邻居噪声"。
     * 真实系统里更细，会按"接口 + 用户等级 + 付费套餐"分配不同的配额。
     */
    private String buildKey(ServerHttpRequest request) {
        String path = request.getURI().getPath();
        String apiPrefix = "/api/agent";
        if (path.startsWith("/api/logs")) {
            apiPrefix = "/api/logs";
        } else if (path.startsWith("/api/rag")) {
            apiPrefix = "/api/rag";
        }

        // 优先用 token 做标识（能识别到"人"），没有 token 时退化用客户端 IP。
        // 注意：网关在反向代理后面时，直接拿 remoteAddress 可能拿到的是上游代理的 IP，
        // 需要按 X-Forwarded-For 的第一段来取，本项目从简。
        String token = request.getQueryParams().getFirst("token");
        if (token == null || token.isBlank()) {
            String authorization = request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
            token = authorization == null ? null : authorization;
        }

        String client = token != null && !token.isBlank() ? token : clientIp(request);
        return client + "|" + apiPrefix;
    }

    private String clientIp(ServerHttpRequest request) {
        InetSocketAddress remoteAddress = request.getRemoteAddress();
        return remoteAddress == null || remoteAddress.getAddress() == null
                ? "unknown" : remoteAddress.getAddress().getHostAddress();
    }

    private Mono<Void> tooManyRequests(ServerWebExchange exchange) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        // Retry-After 是 HTTP 标准头，告诉调用方"过多久再来"，规范的客户端会据此重试
        response.getHeaders().set(HttpHeaders.RETRY_AFTER, "1");
        String body = "{\"code\":429,\"message\":\"请求过于频繁，已触发限流，请稍后重试\"}";
        DataBuffer buffer = response.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(buffer));
    }

    @Override
    public int getOrder() {
        // 放在最前面（负数越小越先执行）：恶意流量要尽早挡掉，
        // 别让它走到鉴权、路由、下游服务才发现该拒绝
        return -100;
    }

    /**
     * 令牌桶。
     *
     * <p>原理：桶里最多装 {@code capacity} 个令牌，按 {@code replenishPerSecond} 的速率连续补充，
     * 每个请求取走 1 个令牌，取不到就拒绝。
     * 于是"桶容量"决定能承受多大的突发，"补充速率"决定长期平均 QPS。
     *
     * <p>并发安全：用 {@code synchronized} 而不是 CAS。
     * 因为一次判断涉及"补充令牌 + 比较 + 扣减"三个步骤，CAS 要写循环很啰嗦；
     * 单个桶的临界区只有几纳秒，锁竞争可以忽略。
     */
    private static final class TokenBucket {

        private final double capacity;
        private final double replenishPerSecond;
        private double tokens;
        private long lastRefillNanos;

        TokenBucket(double capacity, double replenishPerSecond) {
            this.capacity = capacity;
            this.replenishPerSecond = replenishPerSecond;
            this.tokens = capacity;            // 初始装满，允许新客户端第一次就突发
            this.lastRefillNanos = System.nanoTime();
        }

        synchronized boolean tryAcquire() {
            long now = System.nanoTime();
            double elapsedSeconds = (now - lastRefillNanos) / 1_000_000_000.0;
            // 按流逝的时间补充令牌，但不能超过桶容量
            tokens = Math.min(capacity, tokens + elapsedSeconds * replenishPerSecond);
            lastRefillNanos = now;

            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }
    }
}
