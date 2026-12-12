package com.aicoding.opsagent.core.feign;

import com.aicoding.opsagent.core.dto.LogQueryRequest;
import com.aicoding.opsagent.core.dto.LogSearchResult;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

/**
 * log-service 的 Feign 客户端（调用方一侧）。
 *
 * <p><b>Feign 到底做了什么？</b>
 * 这是一个接口，没有实现类。Spring 在启动时用 JDK 动态代理为它生成实现：
 * 调用 {@code search(...)} 时，代理会把方法签名翻译成 HTTP 请求
 * （{@code @PostMapping} 决定路径、{@code @RequestBody} 决定把参数序列化成请求体、
 * 返回值类型决定把响应反序列化成什么对象），然后发出去。
 * 于是远程调用在代码里看起来就是一次普通方法调用 —— 这就是"声明式"的含义。
 *
 * <p><b>{@code name = "log-service"} 是怎么变成真实 IP:PORT 的？</b>
 * <ol>
 *   <li>Feign 拿到服务名 log-service；</li>
 *   <li>LoadBalancer 去 Nacos（DiscoveryClient）拉取该服务名下的所有实例列表；</li>
 *   <li>按负载均衡策略挑一个实例，拼成 http://192.168.x.x:8082；</li>
 *   <li>真正发请求。整个过程不需要任何硬编码地址。</li>
 * </ol>
 *
 * <p><b>{@code url = "${ops-agent.feign.log-url:}"} 是干什么的？</b>
 * 一个本地调试开关：该属性有值时 Feign 直连这个地址、跳过服务发现，
 * 没值时（默认空串）走正常的 Nacos 服务发现。
 * 这样"只想调 log-service、不想起 Nacos"的场景也能跑，排查问题时非常省事。
 */
@FeignClient(name = "log-service", url = "${ops-agent.feign.log-url:}")
public interface LogFeignClient {

    /**
     * 检索日志。路径、方法、请求体结构必须与 log-service 的 LogController 完全一致。
     * 注意这里服务端用的是 POST + JSON body，因为查询条件字段较多，
     * 用 GET + 一堆 @RequestParam 会让调用方和 URL 都很难看。
     */
    @PostMapping("/api/logs/search")
    LogSearchResult search(@RequestBody LogQueryRequest request);
}
