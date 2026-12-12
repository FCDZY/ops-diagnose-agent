package com.aicoding.opsagent.core.dto;

/**
 * 诊断请求。
 *
 * @param conversationId 会话 ID（可选）。传了就带上下文记忆，实现"那这个问题怎么解决"这类省略主语的追问；
 *                       不传就是单次对话。
 *                       真实项目里这个值应该由登录态生成（如 userId + 会话编号），
 *                       本项目让前端/调用方自己传，方便用 curl 演示多轮。
 * @param question       用户的自然语言运维提问，例如"帮我查短链接服务最近5分钟报错，定位根因"
 */
public record DiagnoseRequest(
        String conversationId,
        String question
) {
}
