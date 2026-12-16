package com.aicoding.opsagent.core.agent.context;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.List;

/**
 * 按"轮次单元"裁剪上下文，保证三件事：
 * <ol>
 *   <li>所有 SystemMessage 保留；</li>
 *   <li>第一条用户问题保留（否则模型不知道在回答什么）；</li>
 *   <li>AssistantMessage(toolCalls) 与其后的 ToolResponseMessage 不被拆开。</li>
 * </ol>
 *
 * <p>为什么不能按消息条数硬切？因为 assistant(tool_calls) 和 tool 响应必须成对出现，
 * 拆开后再发给模型，OpenAI 兼容接口会直接返回 400。
 */
public final class ContextTrimmer {

    private static final Logger log = LoggerFactory.getLogger(ContextTrimmer.class);

    private ContextTrimmer() {
    }

    /**
     * @param history            完整对话历史
     * @param maxTokens          token 预算
     * @param keepRecentMessages 除首问外，最多保留多少条最近消息（不会拆散工具调用组）
     */
    public static List<Message> trim(List<Message> history, int maxTokens, int keepRecentMessages) {
        if (history == null || history.isEmpty()) {
            return history == null ? List.of() : history;
        }
        if (TokenEstimator.estimate(history) <= maxTokens) {
            return history;
        }

        List<Message> systems = new ArrayList<>();
        List<Message> rest = new ArrayList<>();
        for (Message message : history) {
            if (message instanceof SystemMessage) {
                systems.add(message);
            } else {
                rest.add(message);
            }
        }

        List<Unit> units = toUnits(rest);
        boolean[] keep = new boolean[units.size()];
        int firstUserUnit = firstUserUnit(units);
        if (firstUserUnit >= 0) {
            keep[firstUserUnit] = true;
        }

        int keptTokens = TokenEstimator.estimate(systems);
        if (firstUserUnit >= 0) {
            keptTokens += TokenEstimator.estimate(units.get(firstUserUnit).messages());
        }

        // 从最近往前"整组"加入；装不下就停，避免为了凑数把更旧的内容塞进来
        int recentMessages = 0;
        int lowerBound = firstUserUnit >= 0 ? firstUserUnit + 1 : 0;
        for (int i = units.size() - 1; i >= lowerBound; i--) {
            if (keep[i]) {
                continue;
            }
            Unit unit = units.get(i);
            if (recentMessages + unit.size() > keepRecentMessages) {
                break;
            }
            int unitTokens = TokenEstimator.estimate(unit.messages());
            if (keptTokens + unitTokens > maxTokens) {
                break;
            }
            keep[i] = true;
            recentMessages += unit.size();
            keptTokens += unitTokens;
        }

        List<Message> trimmed = rebuild(systems, units, keep);
        if (TokenEstimator.estimate(trimmed) > maxTokens) {
            // 极端情况：system + 首问本身就超预算，已经没有内容可删
            log.warn("context still exceeds budget after trimming: maxTokens={}, estimated={}",
                    maxTokens, TokenEstimator.estimate(trimmed));
        }
        if (log.isDebugEnabled()) {
            log.debug("trimmed context: before={} messages/{} tokens, after={} messages/{} tokens",
                    history.size(), TokenEstimator.estimate(history),
                    trimmed.size(), TokenEstimator.estimate(trimmed));
        }
        return trimmed;
    }

    /**
     * 把消息切成不可再分的单元：
     * 普通消息各自一组；assistant(toolCalls) 与紧随其后的 toolResponse 合成一组。
     */
    private static List<Unit> toUnits(List<Message> messages) {
        List<Unit> units = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            Message message = messages.get(i);
            if (message instanceof AssistantMessage assistant && assistant.hasToolCalls()) {
                List<Message> group = new ArrayList<>();
                group.add(assistant);
                int next = i + 1;
                while (next < messages.size() && messages.get(next) instanceof ToolResponseMessage) {
                    group.add(messages.get(next));
                    next++;
                }
                units.add(new Unit(group));
                i = next - 1;
            } else {
                units.add(new Unit(List.of(message)));
            }
        }
        return units;
    }

    private static int firstUserUnit(List<Unit> units) {
        for (int i = 0; i < units.size(); i++) {
            for (Message message : units.get(i).messages()) {
                if (message instanceof UserMessage) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static List<Message> rebuild(List<Message> systems, List<Unit> units, boolean[] keep) {
        List<Message> result = new ArrayList<>(systems);
        for (int i = 0; i < units.size(); i++) {
            if (keep[i]) {
                result.addAll(units.get(i).messages());
            }
        }
        return result;
    }

    private record Unit(List<Message> messages) {
        int size() {
            return messages.size();
        }
    }
}
