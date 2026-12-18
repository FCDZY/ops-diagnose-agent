package com.aicoding.opsagent.core.memory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 简单的对话记忆。
 *
 * <p>作用：让"它刚才说什么？"这种追问能接上上文。
 * 比如用户先问"短链接服务最近 5 分钟报什么错"，接着问"那这个问题怎么解决"，
 * 第二问里没有主语，只有靠记忆才能理解。
 *
 * <p><b>本演示把记忆放在 JVM 内存里，为什么？</b>
 * 因为要保证"clone 下来就能跑"——不用额外起 Redis。
 * 但要清楚它的两个致命缺陷，面试很可能追问：
 * <ol>
 *   <li><b>水平扩容会失效</b>：agent-core 起两个实例，用户第一次请求打到 A、第二次打到 B，
 *       就看不到上文了（负载均衡不保证会话粘性）；</li>
 *   <li><b>重启即丢</b>，也无法做多实例共享和过期管理。</li>
 * </ol>
 *
 * <p><b>内存增长防护（演示项目也做了）</b>：每个会话只保留最近 {@code maxTurns} 轮；
 * 每次读写刷新 lastAccess，{@link #cleanupExpired()} 定时清理超过 TTL 未访问的会话；
 * 会话总数超过上限时按最久未访问淘汰，避免调用方用不同 conversationId 把内存刷爆。
 *
 * <p><b>生产怎么做？</b>把本类的 {@code Map} 换成 Redis：
 * <pre>
 *   // 1) pom 加 spring-boot-starter-data-redis
 *   // 2) yaml 配 spring.data.redis.host/port
 *   // 3) 这里改成：
 *   private final StringRedisTemplate redisTemplate;
 *   // 写入：redisTemplate.opsForList().leftPush(key, json);
 *   //        redisTemplate.expire(key, Duration.ofMinutes(30));
 *   // 读取：redisTemplate.opsForList().range(key, 0, maxTurns - 1);
 * </pre>
 * 接口签名完全不用改，只换存储实现 —— 这也是把它单独抽成一个类的原因。
 */
@Component
public class ConversationMemory {

    private static final Logger log = LoggerFactory.getLogger(ConversationMemory.class);

    /** 每轮问答的记录 */
    public record Turn(String question, String answer) {
    }

    /** 保留最近几轮，超出的丢弃（记忆不是越多越好，太多会挤占上下文、也会引入噪声） */
    private final int maxTurns;

    /** 会话空闲过期时间（毫秒），超过该时间未读写的会话会被定时清理 */
    private final long ttlMillis;

    /** 最多保留的会话数，防止大量不同 conversationId 无限占用内存 */
    private final int maxConversations;

    /** 访问序号，用于淘汰最久未访问的会话（同一毫秒内多次访问也能稳定排序） */
    private final AtomicLong accessSequence = new AtomicLong();

    /** key = conversationId，value = 会话记忆（每个会话最近若干轮问答 + 最近访问时间/序号） */
    private final Map<String, Conversation> store = new ConcurrentHashMap<>();

    @Autowired
    public ConversationMemory(@Value("${ops-agent.agent.memory-max-turns:5}") int maxTurns,
                              @Value("${ops-agent.agent.memory-ttl-minutes:30}") long ttlMinutes,
                              @Value("${ops-agent.agent.memory-max-conversations:1000}") int maxConversations) {
        this.maxTurns = Math.max(1, maxTurns);
        this.ttlMillis = TimeUnit.MINUTES.toMillis(Math.max(0, ttlMinutes));
        this.maxConversations = Math.max(1, maxConversations);
    }

    /** 单元测试/单参数构造：默认 TTL 30 分钟、最多 1000 个会话 */
    public ConversationMemory(int maxTurns) {
        this(maxTurns, 30, 1000);
    }

    /** 追加一轮问答；conversationId 为空表示单次对话，不记录 */
    public void append(String conversationId, String question, String answer) {
        if (conversationId == null || conversationId.isBlank()) {
            return;
        }
        Conversation conversation = store.computeIfAbsent(conversationId, key -> new Conversation());
        int kept;
        synchronized (conversation.turns) {
            conversation.turns.addFirst(new Turn(question, answer));
            while (conversation.turns.size() > maxTurns) {
                conversation.turns.removeLast();
            }
            conversation.touch(accessSequence.incrementAndGet());
            kept = conversation.turns.size();
        }
        if (store.size() > maxConversations) {
            evictOldestOverflow();
        }
        log.debug("会话 [{}] 记忆已更新，当前保留 {} 轮", conversationId, kept);
    }

    /** 读取历史（最新的在前） */
    public List<Turn> history(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return List.of();
        }
        Conversation conversation = store.get(conversationId);
        if (conversation == null) {
            return List.of();
        }
        synchronized (conversation.turns) {
            conversation.touch(accessSequence.incrementAndGet());
            return List.copyOf(conversation.turns);
        }
    }

    /**
     * 定时清理过期会话，防止调用方传入大量 conversationId 导致内存只增不减。
     * 默认每 60 秒执行一次，TTL 默认 30 分钟，可通过配置调整。
     */
    @Scheduled(fixedDelayString = "${ops-agent.agent.memory-cleanup-interval-ms:60000}")
    public void cleanupExpired() {
        long now = System.currentTimeMillis();
        int removed = 0;
        for (Map.Entry<String, Conversation> entry : store.entrySet()) {
            Conversation conversation = entry.getValue();
            synchronized (conversation.turns) {
                if (now - conversation.lastAccessMillis >= ttlMillis
                        && store.remove(entry.getKey(), conversation)) {
                    removed++;
                }
            }
        }
        if (removed > 0) {
            log.debug("清理过期会话 {} 个，当前会话数 {}", removed, store.size());
        }
    }

    /** 会话总数超限时，淘汰最久未访问的会话 */
    private void evictOldestOverflow() {
        while (store.size() > maxConversations) {
            Map.Entry<String, Conversation> oldest = store.entrySet().stream()
                    .min(Comparator.comparingLong(e -> e.getValue().accessSequence))
                    .orElse(null);
            if (oldest == null) {
                return;
            }
            store.remove(oldest.getKey(), oldest.getValue());
        }
    }

    /** 把历史渲染成一段文本，拼进提示词 */
    public String render(String conversationId) {
        List<Turn> turns = history(conversationId);
        if (turns.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("【历史对话（最近 ").append(turns.size()).append(" 轮，最新的在最前面）】\n");
        int index = 1;
        for (Turn turn : turns) {
            sb.append("第 ").append(index++).append(" 轮\n")
                    .append("用户: ").append(turn.question()).append('\n')
                    // 上一轮的报告可能很长，这里截断，只需要让模型知道"聊到哪儿了"
                    .append("助手: ").append(abbreviate(turn.answer(), 300)).append("\n\n");
        }
        return sb.toString();
    }

    public void clear(String conversationId) {
        store.remove(conversationId);
    }

    /** 一个会话的记忆：最近若干轮问答（最新在队首）+ 最近访问时间/访问序号 */
    private static final class Conversation {
        private final Deque<Turn> turns = new ArrayDeque<>();
        private volatile long lastAccessMillis = System.currentTimeMillis();
        private volatile long accessSequence;

        private void touch(long sequence) {
            this.lastAccessMillis = System.currentTimeMillis();
            this.accessSequence = sequence;
        }
    }

    private String abbreviate(String text, int maxLength) {
        if (text == null) {
            return "";
        }
        return text.length() <= maxLength ? text : text.substring(0, maxLength) + "…";
    }
}
