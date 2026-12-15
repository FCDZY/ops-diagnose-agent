package com.aicoding.opsagent.rag.service;

import com.aicoding.opsagent.rag.dto.KnowledgeQueryRequest;
import com.aicoding.opsagent.rag.dto.KnowledgeSearchResult;
import com.aicoding.opsagent.rag.repository.KnowledgeRepository;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 关键词检索打分单元测试：直接构造假 Repository，不连数据库、不连向量库。
 */
class KnowledgeSearchServiceTest {

    private static final KnowledgeRepository.KnowledgeRow POOL_ROW = new KnowledgeRepository.KnowledgeRow(
            1,
            "数据库连接池耗尽（HikariPool Connection is not available）",
            "数据库",
            "HikariPool,连接池,Connection is not available,SQLTransientConnectionException,获取连接超时,等待连接,active,waiting",
            "接口大量返回 500，应用日志出现 HikariPool-1 - Connection is not available, request timed out after 30000ms；连接池监控显示 active 已经等于 maximumPoolSize、waiting 持续大于 0，请求线程全部阻塞在获取连接这一步。",
            "本质不是连接数不够，而是连接被长期占用：1) 存在慢 SQL 或长事务；2) 事务里包住了远程调用（Redis、HTTP、MQ），IO 等待期间一直持有连接；3) 下游 Redis 或数据库超时，线程排队产生放大效应；4) maximumPoolSize 配置过小，扛不住突发流量。",
            "1) 先定位谁在占用连接：执行 SHOW PROCESSLIST，或查 information_schema.processlist 按 Time 倒序；2) 检查代码里 @Transactional 是否包住了远程调用；3) 核对慢查询日志，给相关 SQL 补索引；4) 临时扩容 maximumPoolSize。");

    private static final KnowledgeRepository.KnowledgeRow REDIS_ROW = new KnowledgeRepository.KnowledgeRow(
            2,
            "Redis 命令超时（缓存抖动把数据库拖垮）",
            "缓存",
            "Redis,命令超时,lettuce,Lettuce,timeout,缓存击穿,缓存雪崩,大key,慢命令",
            "日志出现 Redis 命令超时 command=GET key=shortlink:code:xxx timeout=2000ms；随后 MySQL QPS 突增、数据库 CPU 升高、连接池被占满，接口 RT 从几十毫秒涨到数秒。",
            "1) Redis 单节点 CPU 饱和，或存在大 key 导致单条命令阻塞；2) 客户端共享连接被慢命令占用；3) 缓存集中过期造成雪崩；4) 网络抖动或主从切换。",
            "1) 用 redis-cli --latency 和 slowlog get 100 确认是否存在慢命令；2) 禁止 KEYS、HGETALL 这类 O(N) 命令；3) 缓存过期时间加随机抖动；4) 热点 key 使用逻辑过期或互斥锁重建；5) 给 Redis 客户端设置命令超时并做降级兜底。");

    private static KnowledgeSearchService serviceReturning(KnowledgeRepository.KnowledgeRow... rows) {
        KnowledgeRepository repository = new KnowledgeRepository(null) {
            @Override
            public List<KnowledgeRow> coarseRecall(List<String> terms, String category, int rowLimit) {
                return List.of(rows);
            }

            @Override
            public List<String> listCategories() {
                return List.of("数据库", "缓存");
            }

            @Override
            public List<String> listTitles() {
                return List.of("数据库连接池耗尽", "Redis 命令超时");
            }
        };
        // 只测 keyword 模式，向量服务不参与；传 null 即可（keyword 分支不会碰它）
        return new KnowledgeSearchService(repository, null);
    }

    @Test
    void bestMatchingDocRanksFirst() {
        KnowledgeSearchService service = serviceReturning(POOL_ROW, REDIS_ROW);

        KnowledgeSearchResult result = service.search(new KnowledgeQueryRequest("数据库连接池 超时", null, 3, "keyword"));

        assertThat(result.docs()).isNotEmpty();
        assertThat(result.docs().get(0).id()).isEqualTo(1);
        assertThat(result.docs().get(0).snippet()).isNotBlank();
        assertThat(result.tookMs()).isGreaterThanOrEqualTo(0);
        assertThat(String.join(" ", result.matchedTerms())).contains("超时");
    }

    @Test
    void redisQuestionRanksRedisDocFirst() {
        KnowledgeSearchService service = serviceReturning(POOL_ROW, REDIS_ROW);

        KnowledgeSearchResult result = service.search(new KnowledgeQueryRequest("Redis 命令超时", null, 3, "keyword"));

        assertThat(result.docs()).isNotEmpty();
        assertThat(result.docs().get(0).id()).isEqualTo(2);
    }

    @Test
    void blankQueryReturnsTipInsteadOfScanning() {
        KnowledgeSearchService service = serviceReturning();

        KnowledgeSearchResult result = service.search(new KnowledgeQueryRequest("   ", null, 3, "keyword"));

        assertThat(result.docs()).isEmpty();
        assertThat(result.total()).isZero();
        assertThat(result.tip()).isNotBlank().contains("现有分类");
    }
}
