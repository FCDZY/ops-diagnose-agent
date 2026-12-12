package com.aicoding.opsagent.rag;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 运维知识库（RAG）服务启动类。
 *
 * <p>启动方式二选一：
 * <pre>
 *   默认（MySQL）：java -jar rag-service-1.0.0.jar
 *   无 MySQL 演示：java -jar rag-service-1.0.0.jar --spring.profiles.active=h2
 * </pre>
 */
@SpringBootApplication
public class RagServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(RagServiceApplication.class, args);
    }
}
