package com.aicoding.opsagent.core.agent;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 大模型"一轮输出"的解析结果。
 *
 * <p>ReAct 提示词里我们要求模型每次只输出一个 JSON，形如：
 * <pre>
 *   要调工具： {"thought":"...", "action":"search_logs", "actionInput":{...}}
 *   给结论：   {"thought":"...", "finalAnswer":"诊断报告..."}
 * </pre>
 * 这个 record 就是那两种形态的统一载体：{@code action} 和 {@code finalAnswer} 谁不为空，
 * 就代表模型这一轮选择了"继续行动"还是"给出结论"。
 *
 * @param thought     模型的思考过程（ReAct 里的 Thought），会展示在接口返回的推理轨迹里
 * @param action      要调用的工具名；给最终答案时为 null
 * @param actionInput 工具入参（原始 JSON 节点）；给最终答案时为 null
 * @param finalAnswer 最终答案；要继续调工具时为 null
 */
public record LlmAction(
        String thought,
        String action,
        JsonNode actionInput,
        String finalAnswer
) {

    /** 模型是否给出了最终答案 */
    public boolean hasFinalAnswer() {
        return finalAnswer != null && !finalAnswer.isBlank();
    }

    /** 模型是否要求调用工具 */
    public boolean hasAction() {
        return action != null && !action.isBlank();
    }

    /** 入参转成字符串，交给工具解析；没有入参时给一个空对象，避免工具收到 null */
    public String actionInputText() {
        return actionInput == null || actionInput.isNull() ? "{}" : actionInput.toString();
    }

    /** 静态工厂：解析失败时，把模型的原始输出整体当成最终答案（见 ReActAgent#parse 的注释） */
    public static LlmAction ofFinalAnswer(String thought, String finalAnswer) {
        return new LlmAction(thought, null, null, finalAnswer);
    }
}
