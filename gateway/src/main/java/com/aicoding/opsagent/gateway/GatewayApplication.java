package com.aicoding.opsagent.gateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 网关服务启动类。
 *
 * <p>面试可能被问到：为什么这里没有 {@code @EnableDiscoveryClient}？
 * <p>答：Spring Cloud 从 Edgware 版本之后就把它改成"自动装配"了，
 * 只要 classpath 上有注册中心客户端依赖（本项目是 nacos-discovery），
 * 并且配置了 {@code spring.cloud.nacos.discovery.server-addr}，
 * 服务就会自动注册到 Nacos。注解写不写都能跑，但显式写上去更便于阅读。
 *
 * <p>网关自己的路由规则全部写在 application.yml 里，不写 Java 配置类，
 * 这样"改路由不发版"（配合 Nacos 配置中心还能做到热更新）。
 */
@SpringBootApplication
public class GatewayApplication {

    public static void main(String[] args) {
        SpringApplication.run(GatewayApplication.class, args);
    }
}
