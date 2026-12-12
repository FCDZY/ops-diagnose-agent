package com.aicoding.opsagent.core.feign;

import com.aicoding.opsagent.core.dto.KnowledgeQueryRequest;
import com.aicoding.opsagent.core.dto.KnowledgeSearchResult;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

/**
 * rag-service 的 Feign 客户端（调用方一侧）。
 *
 * <p>和 {@link LogFeignClient} 是同一套机制：服务名通过 Nacos 解析成实例地址。
 * 两个 Feign 接口的存在，正好解释了"工具（Tool）"和"远程服务（Service）"的分层关系：
 * <pre>
 *   大模型只需要知道有一个叫 search_knowledge 的工具；
 *   工具内部怎么调远程、走不走服务发现、要不要加缓存，模型一概不关心。
 * </pre>
 * 这层隔离非常重要 —— 换掉后端实现（比如 MySQL 换成向量库）对模型是完全透明的。
 */
@FeignClient(name = "rag-service", url = "${ops-agent.feign.rag-url:}")
public interface RagFeignClient {

    @PostMapping("/api/rag/search")
    KnowledgeSearchResult search(@RequestBody KnowledgeQueryRequest request);
}
