package com.aicoding.opsagent.log;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 日志检索服务启动类。
 *
 * <p>不需要 {@code @EnableDiscoveryClient}：只要 classpath 上有 nacos-discovery，
 * 且配置了 {@code spring.cloud.nacos.discovery.server-addr}，服务会自动注册。
 */
@SpringBootApplication
public class LogServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(LogServiceApplication.class, args);
    }
}
