package com.aicoding.opsagent.core.controller;

import com.aicoding.opsagent.core.agent.AgentEventSink;
import com.aicoding.opsagent.core.agent.DiagnosisEngine;
import com.aicoding.opsagent.core.agent.ToolRegistry;
import com.aicoding.opsagent.core.dto.DiagnoseRequest;
import com.aicoding.opsagent.core.dto.DiagnoseResponse;
import com.aicoding.opsagent.core.dto.ReActStep;
import com.aicoding.opsagent.core.dto.TokenUsage;
import com.aicoding.opsagent.core.dto.ToolInfo;
import com.aicoding.opsagent.core.dto.ToolInvocation;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 智能体对外接口。
 *
 * <pre>
 * POST /api/agent/diagnose                    自然语言提问 -> 诊断 -> 报告 + 推理轨迹（同步，?engine=react|fc）
 * POST /api/agent/diagnose/stream             同上，但以 SSE 流式返回（网关已配好透传）
 * GET  /api/agent/engines                     查看可用的诊断引擎（react=手写 ReAct，fc=原生 Function Calling）
 * GET  /api/agent/tools                       查看当前注册了哪些工具
 * POST /api/agent/tools/{name}/invoke         脱离大模型单独执行某个工具（联调神器）
 * </pre>
 */
@RestController
@RequestMapping("/api/agent")
public class AgentController {

    private static final Logger log = LoggerFactory.getLogger(AgentController.class);

    /** 所有诊断引擎按 name() 建索引（Spring 注入 List<DiagnosisEngine>，React/Fc 各一个） */
    private final Map<String, DiagnosisEngine> engines;
    private final ToolRegistry toolRegistry;
    private final ObjectMapper objectMapper;

    public AgentController(List<DiagnosisEngine> engineList, ToolRegistry toolRegistry, ObjectMapper objectMapper) {
        this.engines = engineList.stream()
                .collect(Collectors.toMap(DiagnosisEngine::name, engine -> engine));
        this.toolRegistry = toolRegistry;
        this.objectMapper = objectMapper;
    }

    /**
     * 核心接口（同步）：接收自然语言运维提问，返回诊断报告和推理轨迹。
     *
     * <pre>
     * {
     *   "conversationId": "demo-001",
     *   "question": "帮我查短链接服务最近5分钟报错，定位根因"
     * }
     * </pre>
     */
    @PostMapping("/diagnose")
    public DiagnoseResponse diagnose(@RequestBody DiagnoseRequest request,
                                     @RequestParam(value = "engine", defaultValue = "react") String engineName) {
        if (request == null || request.question() == null || request.question().isBlank()) {
            // 即使参数不合法，也返回结构完整的 DiagnoseResponse，
            // 调用方（以及以后接的前端）只处理一种响应结构，不用再区分错误格式
            return new DiagnoseResponse(request == null ? null : request.conversationId(),
                    null, engineName, "ERROR", "question 不能为空，请传入自然语言运维提问。",
                    0, 0L, TokenUsage.ZERO, List.of(), List.of(), MDC.get("traceId"));
        }
        DiagnosisEngine engine = engines.get(engineName);
        if (engine == null) {
            return new DiagnoseResponse(request.conversationId(), request.question(), engineName, "ERROR",
                    "未知的 engine: " + engineName + "。可选值：" + engines.keySet(),
                    0, 0L, TokenUsage.ZERO, List.of(), List.of(), MDC.get("traceId"));
        }

        log.info("收到诊断请求: conversationId={}, engine={}, question={}",
                request.conversationId(), engineName, request.question());
        long begin = System.currentTimeMillis();

        try {
            DiagnoseResponse response = engine.diagnose(request.conversationId(), request.question());
            log.info("诊断完成: status={}, 轮次={}, 总耗时={}ms",
                    response.status(), response.steps(), response.elapsedMs());
            return response;
        } catch (Exception e) {
            log.error("诊断执行失败", e);
            return new DiagnoseResponse(request.conversationId(), request.question(), engineName, "ERROR",
                    "诊断执行失败：" + e.getClass().getSimpleName() + " - " + e.getMessage()
                            + "\n\n常见原因：1) 没有配置 DEEPSEEK_API_KEY 环境变量；"
                            + "2) 网络无法访问 api.deepseek.com；3) 账户余额不足。",
                    0, System.currentTimeMillis() - begin, TokenUsage.ZERO, List.of(), List.of(),
                    MDC.get("traceId"));
        }
    }

    /**
     * 流式接口（SSE）：把 ReAct 的每一步和大模型的输出增量实时推给前端。
     *
     * <h3>为什么用 SSE 而不是 WebSocket？</h3>
     * 这个场景是"客户端发一次请求，服务端持续单向推送"，正是 SSE 的主场：
     * 基于普通 HTTP、浏览器有原生 {@code EventSource}、断线自动重连、
     * 服务端不需要维护会话状态；而 WebSocket 是全双工，用在这里属于杀鸡用牛刀。
     *
     * <h3>事件格式（前端按 event 名分别处理）</h3>
     * <pre>
     * event: start   data: {"conversationId":"demo-001","tools":["search_knowledge","search_logs"]}
     * event: token   data: {"thought":"我先查一下最近  （模型原始输出的增量片段，JSON 可能被切成两半）
     * event: round   data: {"round":1,"llmMs":3210}                        ← 本轮大模型调用耗时
     * event: tool_start data: {"round":1,"tool":"search_logs","input":"{...}"}
     * event: tool_end   data: {"round":1,"tool":"search_logs","costMs":12,"success":true}
     * event: step    data: {"step":1,"thought":"...","action":"search_logs","observation":"..."}   ← 完整的一步
     * event: done    data: {"engine":"react","status":"FINISHED","usage":{...},
     *                        "toolInvocations":[...],"trace":[...]}                                  ← 最终结构化结果
     * event: error   data: {"message":"诊断执行失败：..."}
     * </pre>
     * 前端推荐做法：用 {@code token} 事件做"打字机"效果，用 {@code step} 事件渲染推理时间线，
     * 最后用 {@code done} 事件里的 {@code answer} 覆盖成排版好的最终报告。
     *
     * <h3>实现要点：两件事必须做对</h3>
     * <ol>
     *   <li><b>阻塞循环必须放到独立线程</b>：ReAct 循环内部是 {@code chatModel.stream().toIterable()}
     *       这样的阻塞调用，如果直接在 Netty 事件循环线程里跑，会把整个网关/服务的 IO 线程卡死。
     *       所以用 {@code Schedulers.boundedElastic()}（专门为阻塞任务准备的弹性线程池）来执行。</li>
     *   <li><b>客户端断开要能感知</b>：{@code FluxSink.isCancelled()} 会在浏览器关闭连接后变成 true，
     *       我们把它透传给 Agent，让它提前结束循环，避免继续白烧大模型 token。</li>
     * </ol>
     */
    @PostMapping(value = "/diagnose/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> diagnoseStream(@RequestBody DiagnoseRequest request,
                                                        @RequestParam(value = "engine", defaultValue = "react") String engineName) {
        String conversationId = request == null ? null : request.conversationId();
        String question = request == null ? null : request.question();

        if (question == null || question.isBlank()) {
            return Flux.just(event("error", "{\"message\":\"question 不能为空\"}"));
        }
        DiagnosisEngine engine = engines.get(engineName);
        if (engine == null) {
            return Flux.just(event("error",
                    toJson(Map.of("message", "未知的 engine: " + engineName + "。可选值：" + engines.keySet()))));
        }

        log.info("收到流式诊断请求: conversationId={}, engine={}, question={}",
                conversationId, engineName, question);

        // 捕获当前（请求）线程里的 traceId：boundedElastic 是另一个线程，MDC 不会自动继承
        final String traceId = MDC.get("traceId");
        // Flux.create：由我们自己控制什么时候往下游推数据（适合把阻塞式逻辑桥接成响应式流）
        return Flux.create(sink -> Schedulers.boundedElastic().schedule(() -> {
            if (traceId != null) {
                MDC.put("traceId", traceId);   // 恢复给日志与 Feign 拦截器使用
            }
            try {
                engine.diagnoseStream(conversationId, question, new SseEventSink(sink, traceId));
                if (!sink.isCancelled()) {
                    sink.complete();     // 正常结束，SSE 连接关闭
                }
            } catch (Exception e) {
                log.error("流式诊断异常", e);
                if (!sink.isCancelled()) {
                    sink.next(event("error", toJson(Map.of("message", "诊断异常：" + e.getMessage()))));
                    sink.complete();
                }
            } finally {
                MDC.remove("traceId");
            }
        }));
    }

    /** 查看工具注册表：这些就是智能体当前"会用的工具"，也是喂给大模型的提示词内容 */
    @GetMapping("/tools")
    public List<ToolInfo> tools() {
        return toolRegistry.all().stream()
                .map(tool -> new ToolInfo(tool.name(), tool.description(), tool.inputExample()))
                .toList();
    }

    /** 查看可用的诊断引擎：react=手写 ReAct（文本 JSON 协议），fc=原生 Function Calling（tools 协议） */
    @GetMapping("/engines")
    public List<String> engines() {
        return engines.keySet().stream().sorted().toList();
    }

    /**
     * 单独执行一个工具（不需要大模型参与）。
     *
     * <p>用途：联调时快速确认"Feign 通不通、Nacos 有没有这个服务、工具返回格式对不对"。
     * 排查 Agent 问题第一步永远是先确认工具本身是好的，否则模型再怎么努力也拿不到正确数据。
     *
     * <p>请求体直接用原始 JSON，例如：
     * {@code {"serviceName":"shortlink-service","level":"ERROR","minutes":10,"limit":5}}
     */
    @PostMapping("/tools/{toolName}/invoke")
    public ToolInvokeResult invoke(@PathVariable String toolName,
                                   @RequestBody(required = false) String actionInput) {
        log.info("手动执行工具: {}，入参: {}", toolName, actionInput);
        // ToolRegistry.execute 内部已经做了异常兜底，任何失败都会变成一句可读的文本
        return new ToolInvokeResult(toolName, toolRegistry.execute(toolName, actionInput));
    }

    /** 工具单独执行的结果包装（用 record 免去写 DTO 类，属于演示用的小技巧） */
    public record ToolInvokeResult(String toolName, String observation) {
    }

    /**
     * {@link AgentEventSink} 的 SSE 实现：把 Agent 的回调翻译成 SSE 事件。
     *
     * <p>这个类就是"Agent 不认识 WebFlux"的隔离层 —— 依赖倒置里的实现类。
     */
    private final class SseEventSink implements AgentEventSink {

        private final FluxSink<ServerSentEvent<String>> sink;
        private final String traceId;

        private SseEventSink(FluxSink<ServerSentEvent<String>> sink, String traceId) {
            this.sink = sink;
            this.traceId = traceId == null ? "" : traceId;
        }

        @Override
        public void onStart(String conversationId, List<String> toolNames) {
            emit("start", toJson(Map.of(
                    "conversationId", conversationId == null ? "" : conversationId,
                    "traceId", traceId,
                    "tools", toolNames)));
        }

        @Override
        public void onToken(String delta) {
            // token 是高频事件，直接发原始文本：SSE 规范会自动把内容里的换行拆成多个 data: 行，
            // 每包一层 JSON 都要多一次序列化，这里省掉
            emit("token", delta);
        }

        @Override
        public void onStep(ReActStep step) {
            emit("step", toJson(step));
        }

        @Override
        public void onRound(int round, long llmMs) {
            emit("round", toJson(Map.of("round", round, "llmMs", llmMs)));
        }

        @Override
        public void onToolStart(int round, String toolName, String actionInput) {
            emit("tool_start", toJson(Map.of("round", round, "tool", toolName,
                    "input", actionInput == null ? "" : actionInput)));
        }

        @Override
        public void onToolEnd(int round, ToolInvocation invocation) {
            emit("tool_end", toJson(Map.of("round", round, "tool", invocation.name(),
                    "costMs", invocation.costMs(), "success", invocation.success())));
        }

        @Override
        public void onDone(DiagnoseResponse response) {
            emit("done", toJson(response));
        }

        @Override
        public void onError(String message) {
            emit("error", toJson(Map.of("message", message)));
        }

        @Override
        public boolean isCancelled() {
            return sink.isCancelled();
        }

        private void emit(String eventName, String data) {
            if (sink.isCancelled()) {
                return;
            }
            // ServerSentEvent 会被 Spring 的编解码器写成 "event: xxx\ndata: yyy\n\n"
            sink.next(ServerSentEvent.builder(data).event(eventName).build());
        }
    }

    private ServerSentEvent<String> event(String eventName, String data) {
        return ServerSentEvent.<String>builder(data).event(eventName).build();
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            // 序列化失败不能把整个流打断，降级成一句普通文本
            log.warn("SSE 事件序列化失败: {}", e.getMessage());
            return "{\"message\":\"事件序列化失败\"}";
        }
    }
}
