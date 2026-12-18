package com.aicoding.opsagent.core;

import com.aicoding.opsagent.core.config.OpsAgentProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 智能体核心服务启动类。
 *
 * <p>{@code @EnableFeignClients}：开启 Feign 客户端扫描，
 * 扫描 {@code com.aicoding.opsagent.core.feign} 包下所有带 {@code @FeignClient} 的接口，
 * 为它们生成动态代理 Bean 并注册到 Spring 容器。
 * 之后工具类里直接 {@code @Autowired} 注入这个接口就能像调本地方法一样发 HTTP 请求。
 *
 * <p>{@code @EnableScheduling}：开启定时任务，供 {@code ConversationMemory} 定时清理过期会话使用。
 */
@SpringBootApplication
@EnableFeignClients(basePackages = "com.aicoding.opsagent.core.feign")
@EnableScheduling
@EnableConfigurationProperties(OpsAgentProperties.class)
public class AgentCoreApplication {

    public static void main(String[] args) {
        SpringApplication.run(AgentCoreApplication.class, args);
    }
}
