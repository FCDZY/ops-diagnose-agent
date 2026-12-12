package com.aicoding.opsagent.gateway.filter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 简易 Token 鉴权全局过滤器。
 *
 * <h3>为什么鉴权要放在网关，而不是每个服务自己写一遍？</h3>
 * 四个服务各写一遍 = 四份重复代码 + 四套可能的实现差异（漏一个就是安全漏洞）。
 * 网关是流量的唯一入口，在这里统一拦一道，下游服务就可以假设"进来的请求已经认证过"。
 * 这也是"横切关注点（Cross-Cutting Concern）上移到网关"的典型例子，
 * 同类还有：限流、日志埋点、灰度路由、CORS。
 *
 * <h3>实现方式：为什么不用 Spring Security？</h3>
 * 演示项目只需要"比对字符串"，引 Spring Security 会带来一整套过滤器链、
 * 默认登录页、CSRF 配置，收益远小于成本。生产环境该用 JWT + 公钥验签，
 * 或者接入公司统一的认证中心（网关只做验签和用户信息透传）。
 *
 * <h3>token 怎么传？两种都支持（这里有个真实的坑）</h3>
 * <ol>
 *   <li>{@code Authorization: Bearer demo-token-123} —— 常规姿势，curl / 前端 fetch 都能用；</li>
 *   <li>{@code ?token=demo-token-123} —— <b>SSE 场景必须支持</b>：
 *       浏览器的 {@code EventSource} API 不支持自定义请求头，
 *       没法带 Authorization，只能把 token 放在 URL 查询参数里。
 *       如果网关只认请求头，前端接 SSE 就会一直 401。</li>
 * </ol>
 * 当然用查询参数传 token 有副作用：token 会进浏览器历史、网关访问日志、Referer。
 * 生产做法是"用一次性短时票据换 SSE 连接"（先 POST 拿 ticket，再带上 ticket 建流），
 * 演示项目从简，但要知道这个风险。
 */
@Component
public class TokenAuthFilter implements GlobalFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(TokenAuthFilter.class);

    private static final String BEARER_PREFIX = "Bearer ";

    private final boolean enabled;
    private final Set<String> tokens;
    private final List<String> whitelist;

    public TokenAuthFilter(@Value("${ops-gateway.auth.enabled:true}") boolean enabled,
                           @Value("${ops-gateway.auth.tokens:}") String tokens,
                           @Value("${ops-gateway.auth.whitelist:/actuator}") String whitelist) {
        this.enabled = enabled;
        this.tokens = Arrays.stream(tokens.split(","))
                .map(String::trim)
                .filter(token -> !token.isEmpty())
                .collect(Collectors.toSet());
        this.whitelist = Arrays.stream(whitelist.split(","))
                .map(String::trim)
                .filter(path -> !path.isEmpty())
                .toList();
        if (enabled && this.tokens.isEmpty()) {
            // 开着鉴权却没有配任何 token = 所有请求都会被拒，这属于配置事故，启动时就该吼一嗓子
            log.error("鉴权已开启但 ops-gateway.auth.tokens 为空，所有请求都会被拒绝！");
        }
        log.info("Token 鉴权初始化: enabled={}, token 数量={}, 白名单={}", enabled, this.tokens.size(), this.whitelist);
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        if (!enabled) {
            return chain.filter(exchange);
        }

        ServerHttpRequest request = exchange.getRequest();
        String path = request.getURI().getPath();

        // 1) 跨域预检请求必须放行：浏览器发 OPTIONS 时不会带 Authorization，
        //    拦掉它会导致前端所有跨域请求直接失败（这个坑很常见）
        if (HttpMethod.OPTIONS.equals(request.getMethod())) {
            return chain.filter(exchange);
        }

        // 2) 白名单路径放行（健康检查、监控探针）
        if (isWhitelisted(path)) {
            return chain.filter(exchange);
        }

        // 3) 校验 token
        String token = resolveToken(request);
        if (token != null && tokens.contains(token)) {
            log.debug("鉴权通过: path={}", path);
            // 真实项目一般在这里把用户身份写进请求头透传给下游，例如：
            //   exchange.mutate().request(r -> r.header("X-User-Id", userId))
            // 下游服务就可以直接信任这个头（前提是下游不能被绕过网关直接访问）
            return chain.filter(exchange);
        }

        log.warn("鉴权失败: path={}, 是否携带 token={}", path, token != null);
        // 出于安全考虑，不回显用户传的 token，也不区分"没传"和"传错了"
        return unauthorized(exchange);
    }

    /**
     * 从请求里取 token：优先请求头，其次查询参数。
     * 之所以要兼容查询参数，是因为浏览器 EventSource（SSE）不能自定义请求头。
     */
    private String resolveToken(ServerHttpRequest request) {
        String authorization = request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (authorization != null && authorization.startsWith(BEARER_PREFIX)) {
            return authorization.substring(BEARER_PREFIX.length()).trim();
        }
        return request.getQueryParams().getFirst("token");
    }

    private boolean isWhitelisted(String path) {
        return whitelist.stream().anyMatch(prefix -> path.equals(prefix) || path.startsWith(prefix + "/"));
    }

    /** 返回 401 + JSON，而不是重定向到登录页 —— 前后端分离项目里，接口就该返回结构化的错误 */
    private Mono<Void> unauthorized(ServerWebExchange exchange) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.UNAUTHORIZED);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        String body = "{\"code\":401,\"message\":\"未认证或 token 无效。请在请求头携带 Authorization: Bearer <token>，"
                + "或在查询参数中携带 ?token=<token>（SSE 场景）\"}";
        DataBuffer buffer = response.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(buffer));
    }

    @Override
    public int getOrder() {
        // 排限流之后（-100 -> -90）：先挡住超额流量，再谈身份，
        // 避免海量未认证请求白白消耗鉴权开销
        return -90;
    }
}
