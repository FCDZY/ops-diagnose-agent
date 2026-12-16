# 失败边界实验（第 3 步）

> 目的：验证系统在三类「不按剧本走」的场景下**不崩、不编、可控**：
> 越界提问（负样本）、工具挂掉（超时 / 不可用）、轮次打满（max-steps）。
>
> 时间：2026-12-15；模型：DeepSeek `deepseek-flash`；Spring AI 1.1.2；Nacos 3.2.4。
> 原始结果：本目录 `boundary-*.json`。

## 一、结论一览

| 场景 | 结果 | 关键数据 |
|------|------|----------|
| 负样本越界（天气） | 明确拒答、0 次工具调用 | 1 轮 / 2.4s / 341 字 |
| 工具超时（read-timeout 15s） | HTTP 200 + 错误 Observation，不抛 500 | 15.06s |
| 工具不可用（连接被拒） | HTTP 200 + 错误 Observation | 0.02s |
| 日志服务不可用 + 完整诊断 | `FINISHED`，报告如实说明「日志不可用」 | 5 轮 / 23.4s |
| max-steps=1（ReAct，历史） | 强制收敛，`MAX_STEPS_REACHED` | 2 轮 / 12.4s / 3753 字 |
| max-steps=1（FC） | 强制收敛，一轮并行 2 个 tool_call | 2 轮 / 12.1s / 4398 字 |

## 二、实验 A：负样本拒答

**问题**：`今天上海天气怎么样`（完全越界，不属于运维故障）

**结果**（`boundary-negative-weather.json`）：

- `status=FINISHED`、`steps=1`、`elapsedMs=2438`、`answerLen=341`
- `trace` 里没有 `action` —— **没有调用任何工具**
- 回答开头：

> 该问题**无法回答**：我当前可用的工具只有 `search_knowledge`（运维知识库检索）和 `search_logs`（短链接系统日志检索），两者都不包含实时气象数据，因此无法获取「上海今天的天气」。
> ……本次请求并非线上故障诊断类问题……

**机制**：系统提示词要求「没有依据就明确说不知道」；模型判断工具无法回答该问题后直接输出 `finalAnswer`，于是 `steps=1` 且没有 tool 调用。

**诚实的局限**：20 题 e2e 里还有 3 道负样本（Q18 K8s / Q19 CORS / Q20 429），它们**没有拒答成功**：
Mock 日志服务对 `shortlink-service` 永远返回同一套「Redis 超时 → 连接池耗尽 → 500」的固定故障链，
模型调用 `search_logs` 拿到「有日志」后，就被引向了连接池/Redis 的诊断。
所以负样本拒答**依赖模型判断 + 真实的数据边界**：换真实日志、或让工具在无数据时返回明确的
「无数据 + 可检索服务/分类列表」提示，效果才会稳定。这也说明 Mock 数据只适合演示主链路，不能代表真实日志分布。

## 三、实验 B：工具超时 / 不可用降级

### 3.1 零成本边界检查（主实例 8081，`/api/agent/tools/{name}/invoke`）

| 输入 | 返回的 Observation |
|------|--------------------|
| 不存在的工具 `not_exist` | `错误：不存在名为 not_exist 的工具。可用工具：[search_knowledge, search_logs]。请从可用工具中选择一个重新调用。` |
| `search_logs` 入参 `this-is-not-json` | `错误：工具 search_logs 执行失败（IllegalArgumentException）：入参不是合法 JSON。期望格式：{"serviceName":"shortlink-service","level":"ERROR","minutes":5,"limit":10}，实际收到：this-is-not-json。可以尝试调整参数或改用其他工具。` |
| `serviceName=payment-service` | `【日志检索结果】服务=payment-service \| 命中=0 条 \| …提示：服务名 'payment-service' 不在采集范围内，当前可检索的服务有：[shortlink-admin, shortlink-service]。请用其中之一重新查询。` |
| `serviceName=shortlink-service, level=ERROR` | 正常命中 3 条合成日志 |

### 3.2 真实 Feign 超时（`boundary-timeout.json`）

- 起一个 Node「挂起服务器」监听 `19999`：接受连接但永不响应；临时把 `ops-agent.feign.log-url` 指向它
- `POST http://127.0.0.1:8091/api/agent/tools/search_logs/invoke`（临时 agent-core 实例，不注册 Nacos）
- **HTTP 200，耗时 15.057s**（`application.yml` 里 `spring.cloud.openfeign.client.config.default.read-timeout: 15000`）
- Observation：

```
错误：工具 search_logs 执行失败（RetryableException）：Read timed out executing POST
http://127.0.0.1:19999/api/logs/search。可以尝试调整参数或改用其他工具。
```

### 3.3 工具不可用（`boundary-unavailable.json`）

- 杀掉挂起服务器后再调同一个接口
- **HTTP 200，耗时 0.022s**
- Observation：

```
错误：工具 search_logs 执行失败（RetryableException）：Connection refused: getsockopt executing
POST http://127.0.0.1:19999/api/logs/search。可以尝试调整参数或改用其他工具。
```

### 3.4 真实大模型诊断：日志服务不可用（`boundary-tool-down.json`）

**问题**：`短链接服务最近 5 分钟报错，帮我定位根因`；日志 Feign 指向死端口，知识库正常。

- `status=FINISHED`、`steps=5`、`elapsedMs=23415`
- trace：`search_logs` 失败 → `search_logs` 重试失败 → `search_knowledge` 命中 3 篇 → `search_logs` 再失败 → 直接结论
- 报告开头（如实说明，不编造）：

> ## 一、故障现象
> 本次排查中，**未能取得任何短链接服务的业务日志**，因此无法确认短链接服务本身存在何种报错。
> 实际观测到的唯一异常为：日志检索接口不可用。
> | 轮次 | 调用 | 参数 | 结果 |
> | 1 | search_logs | … | 失败：`RetryableException: Connection refused…` |
> …

**关键实现**：`ToolRegistry.execute()` **永不抛异常**，把未知工具 / 非法入参 / Feign 异常都转成一段
**可动作的错误 Observation** 回灌给模型（`可以尝试调整参数或改用其他工具` 这句话本身就是引导模型下一步的 prompt）。
所以下游挂掉时 Agent 不会 500，而是重试、换工具，最后如实汇报「查不到日志」。

**局限**：只做了「异常转 Observation」，**没有熔断 / 重试退避**——模型会真的重试（本次 `search_logs` 调了 3 次）；
上生产要接 Resilience4j / Sentinel，并给工具调用加超时预算。

## 四、实验 C：max-steps 强制收敛

临时实例 `--ops-agent.agent.max-steps=1`，问题：`短链接服务最近 5 分钟报错，帮我定位根因`。
（历史实验中 ReAct / FC 两个引擎均如此验证；当前 main 仅保留 FC）

| 引擎 | status | steps | 耗时 | 报告字数 | trace |
|------|--------|-------|------|----------|-------|
| ReAct（历史） | `MAX_STEPS_REACHED` | 2 | 12.4s | 3753 | step1 查日志；step2「达到最大轮次，强制收敛」 |
| FC | `MAX_STEPS_REACHED` | 2 | 12.1s | 4398 | step1 两个并行 `search_logs`（各一条 trace）；step2 强制收敛 |

- 收敛方式：`forceFinalAnswer()` **不带 tools** 再调一次模型，提示基于已有 Observation 输出完整 `finalAnswer`；
  所以轮次上限不是「直接截断」，用户仍能拿到一份完整报告，状态明确标为 `MAX_STEPS_REACHED`。
- FC 的 `steps` 按 **LLM 轮数**算（`maxSteps + 1`），不是 trace 条数：一轮并行 2 个 tool_call 只记 1 轮。
- 局限：`steps=2` 里第 2 轮是强制收敛轮，不是模型自愿结束；如果模型第一轮就乱调工具，报告质量会明显变差。

## 五、局限汇总（面试主动说）

1. **LLM 侧还没降级**：DeepSeek API 挂了/超时没有重试、熔断、备用模型；目前只有 Feign 工具侧的超时（connect 3s / read 15s）。
2. **没有熔断/退避**：工具异常只回灌，模型可能反复重试烧轮次（实测日志挂掉时重试 3 次）。
3. **负样本拒答依赖模型与数据边界**：Q18–Q20 被 Mock 固定故障链误导；真实库要避免「任何 query 都有结果」的假象。
4. **max-steps 实验是临时调小到 1 的边界验证**，不代表默认 6 轮的平均行为；默认 6 轮的分布见 `eval/e2e-compare.md`。

## 六、面试话术（一段，可直接背）

> 「我专门做了失败边界实验，分三类：**越界、工具挂、轮次打满**。
> 越界问天气，模型 1 轮、0 次工具调用，直接说工具不含实时气象数据、无法回答——它知道该拒答而不是编。
> 工具挂，我把日志服务指向一个只连不回的端口模拟读超时：Feign 15 秒超时抛异常，但 `ToolRegistry` 把这个异常转成
> 一段「错误：工具 search_logs 执行失败…可以尝试调整参数或改用其他工具」的 Observation 回灌给模型，HTTP 仍然是 200，没有 500；
> 真实跑一次诊断，模型看到日志不可用后重试、又转向知识库，5 轮 23 秒，最后报告第一句就是「未能取得任何业务日志，实际观测到的唯一异常是日志检索接口不可用」。
> 轮次上限我用 `max-steps=1` 验证：Function Calling 引擎在强制收敛那轮输出完整报告，状态是 `MAX_STEPS_REACHED`；
> 一轮并行多个 tool_call 时，`steps` 按 LLM 轮数算，不能按 trace 条数算（历史双引擎对照里 ReAct 也同样验证过）。
> 我也说局限：目前只做到「异常转 Observation」，还没接熔断和退避，模型会真的重试；负样本拒答也受 Mock 日志影响——
> Q18 到 Q20 明明越界，但 Mock 日志永远返回固定故障链，模型会被误导，所以不是模型不听话，而是测试数据要真实、工具要学会表达「无数据」。」

## 七、复现方式

```powershell
# 1) 负样本拒答（主实例 8081 即可，需要 DEEPSEEK key）
curl.exe -s -X POST "http://127.0.0.1:8081/api/agent/diagnose" `
  -H "Content-Type: application/json; charset=utf-8" `
  --data-binary '{"conversationId":"boundary-negative-weather","question":"今天上海天气怎么样"}'

# 2) 工具超时：Node 起一个只接受连接不响应的服务，临时实例把 log-url 指过去
node eval/tmp-hang.js   # 监听 127.0.0.1:19999，永不响应
java -jar agent-core/target/agent-core-1.0.0.jar `
  --server.port=8091 --spring.cloud.nacos.discovery.register-enabled=false `
  --ops-agent.feign.log-url=http://127.0.0.1:19999
curl.exe -s -X POST "http://127.0.0.1:8091/api/agent/tools/search_logs/invoke" `
  -H "Content-Type: application/json; charset=utf-8" `
  --data-binary '{"serviceName":"shortlink-service","level":"ERROR","minutes":5,"limit":3}'

# 3) max-steps 强制收敛
java -jar agent-core/target/agent-core-1.0.0.jar `
  --server.port=8091 --spring.cloud.nacos.discovery.register-enabled=false `
  --ops-agent.agent.max-steps=1
curl.exe -s -X POST "http://127.0.0.1:8091/api/agent/diagnose" `
  -H "Content-Type: application/json; charset=utf-8" `
  --data-binary '{"conversationId":"boundary-max-steps","question":"短链接服务最近 5 分钟报错，帮我定位根因"}'
```

**注意**：临时实例要用 `--spring.cloud.nacos.discovery.register-enabled=false`，否则会注册到 Nacos，
网关负载均衡可能把正式流量分到它上面；实验结束记得 `Stop-Process` 掉临时进程。
