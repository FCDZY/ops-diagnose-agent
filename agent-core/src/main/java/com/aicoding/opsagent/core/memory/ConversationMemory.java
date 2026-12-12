package com.aicoding.opsagent.core.memory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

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

    /** key = conversationId，value = 最近的若干轮问答（最新的在队首） */
    private final Map<String, Deque<Turn>> store = new ConcurrentHashMap<>();

    public ConversationMemory(@Value("${ops-agent.react.memory-max-turns:5}") int maxTurns) {
        this.maxTurns = maxTurns;
    }

    /** 追加一轮问答；conversationId 为空表示单次对话，不记录 */
    public void append(String conversationId, String question, String answer) {
        if (conversationId == null || conversationId.isBlank()) {
            return;
        }
        Deque<Turn> turns = store.computeIfAbsent(conversationId, key -> new ArrayDeque<>());
        synchronized (turns) {
            turns.addFirst(new Turn(question, answer));
            while (turns.size() > maxTurns) {
                turns.removeLast();
            }
        }
        log.debug("会话 [{}] 记忆已更新，当前保留 {} 轮", conversationId, turns.size());
    }

    /** 读取历史（最新的在前） */
    public List<Turn> history(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return List.of();
        }
        Deque<Turn> turns = store.get(conversationId);
        if (turns == null) {
            return List.of();
        }
        synchronized (turns) {
            return List.copyOf(turns);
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

    private String abbreviate(String text, int maxLength) {
        if (text == null) {
            return "";
        }
        return text.length() <= maxLength ? text : text.substring(0, maxLength) + "…";
    }
}
