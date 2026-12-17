<div align="center">

# 运维诊断 Agent 微服务系统

**用自然语言提问，让 AI 智能体自主查日志、查知识库，输出带证据链的故障诊断报告**

Spring Boot 4.0 · Spring Cloud 2025.1 · Spring Cloud Alibaba 2025.1 · Spring AI 2.0 · Function Calling Agent · OpenFeign · Nacos · SSE

</div>

---

## 这个项目解决什么问题

线上出故障时，工程师要在**日志系统、知识库、监控面板**之间来回切换，既慢又依赖个人经验。

本项目让用户在网关发一句自然语言提问：

> "帮我查短链接服务最近 5 分钟为什么大量报错，定位根因"

后端智能体以 **Function Calling（原生工具调用）模式**自主工作（模型返回 `tool_calls`，由智能体循环执行工具并回灌结果）：

```
第 1 轮  查 ERROR 日志    → 发现 HikariPool 连接池耗尽、接口 500
第 2 轮  查 WARN 日志     → 发现 Redis 命令超时、连接池 waiting 持续上涨（更早的线索）
第 3 轮  查运维知识库     → 检索到标准处置方案
第 4 轮  输出诊断报告     → 含故障现象 / 根因分析 / 证据链表格 / 处置建议
```

**这条因果链在代码里没有任何硬编码——是模型自己推出来的。**

实测（真实 DeepSeek 模型）：**4 轮推理、17 秒、3474 字报告**，通过 SSE 流式推送 **2127 个 token 增量**，首字节 **446ms**。

---

## 架构

```
                        浏览器 / curl
                             │
                             ▼
      ┌──────────────────────────────────────────────┐
      │  gateway :8080       Spring Cloud Gateway     │
      │  ① 令牌桶限流 → 429 + Retry-After              │
      │  ② Token 鉴权（Bearer / ?token=） → 401 JSON   │
      │  ③ 路由 lb://服务名（Nacos 服务发现）            │
      │  ④ SSE 流式透传                                │
      └──────────────────────┬───────────────────────┘
                             │ /api/agent/**
                             ▼
      ┌──────────────────────────────────────────────┐
      │  agent-core :8081    FC Agent 核心             │
      │                                                │
      │   FcAgent ─────► ToolRegistry ──► ChatModel    │
      │        │              │            (DeepSeek)  │
      │        │      ┌───────┴────────┐               │
      │        │      ▼                ▼               │
      │        │  SearchLogsTool  SearchKnowledgeTool  │
      │        └──────┼────────────────┼──────────────┘
      │            (Feign)         (Feign)
      └───────────────┼────────────────┼──────────────┘
                      ▼                ▼
            ┌──────────────┐  ┌──────────────┐
            │ log-service  │  │ rag-service  │
            │ :8082        │  │ :8083        │
            │ 日志采集检索  │  │ 知识库检索    │
            │ (Mock ES)    │  │ (MySQL)      │
            └──────┬───────┘  └──────────────┘
                   │ 采集日志
            ┌──────▼───────────────┐
            │ 短链接 SpringBoot 单体 │  ← 被监控业务（独立项目）
            └──────────────────────┘
```

| 模块 | 端口 | 职责 | 技术要点 |
|---|---|---|---|
| **agent-gateway** | 8080 | 统一入口、路由、限流、鉴权、SSE 透传 | Gateway WebFlux、自定义 `GlobalFilter` |
| **agent-core** | 8081 | 智能体编排、工具注册与执行、报告生成 | Spring AI、原生 Function Calling、OpenFeign |
| **log-service** | 8082 | 采集并检索被监控业务的日志 | Spring MVC、Mock ES（内存合成） |
| **rag-service** | 8083 | 运维知识库存储与三模式检索 | Spring MVC、JdbcTemplate、MySQL/H2、Jieba、Redis Stack 向量库 |

---

## 核心设计（面试重点）

**① 手写 Function Calling 外层循环，工具执行交给 Spring AI `ToolCallingManager`**

模型返回原生 `tool_calls` 后，由 Spring AI 2.0 的 `ToolCallingManager.executeToolCalls(prompt, response)` 执行工具并生成下一轮消息；我们掌控外层轮次循环与 trace：用 `chatModel.getOptions().mutate()` 注入 `toolCallbacks`，通过 `OpsToolCallback` + `ToolInvocationRecorder` 记录每次工具调用耗时/成败（同时兜底未知工具的异常）。换来 **可审计**（每一步都在返回的 `trace` 里，含 `llmMs/toolMs/toolSuccess`）、**可控**（轮次上限、提示词、降级策略、超时重试、上下文裁剪）、**可讲**（能一行行解释 Agent 怎么运转）。

**② 工具注册 = Spring 集合注入 + Map 索引**

```java
public ToolRegistry(List<OpsTool> opsTools) {   // Spring 注入所有工具实现
    for (OpsTool tool : opsTools) tools.put(tool.name(), tool);
}
```

新增能力 = 新增一个 `@Component`，Agent 主循环**一行都不用改**（开闭原则）。

**③ 工具要为大模型的上下文预算负责**

log-service 返回的完整 JSON 含 `traceId/logger/thread`，10 条日志就能吃掉几千 token。所以工具层会压缩成 `时间 [级别] (线程) 类名 - 正文` 的紧凑文本并截断。**这是 Agent 工程和普通接口开发最大的差别。**

**④ 工具执行失败要变成 Observation，而不是抛异常**

把错误也当成一种"观测结果"回灌给模型，它才有机会自己纠正（换参数、换工具）；直接抛异常，循环就断了。

**⑤ 网关鉴权必须支持 `?token=`**

浏览器的 `EventSource`（SSE）**不能自定义请求头**，只认 `Authorization` 的话前端根本用不了 SSE。

**⑥ 限流用自研令牌桶，并明确知道它的边界**

官方 `RequestRateLimiter` 依赖 Redis。自研零依赖，但**多实例部署时每个实例各限各的，集群下不准**——这个局限我在代码注释和文档里都主动标注了。

**⑦ 演进：从手写 ReAct 到原生 Function Calling（有数据支撑的取舍）**

P1 阶段曾在同一套 `OpsTool` 定义上并列实现两种协议：手写文本 ReAct 与原生 Function Calling（`ToolRegistry.asToolCallbacks()` 把 `OpsTool` 适配成 `ToolCallback`）。20 题同题对照（`eval/e2e-compare.md`）：FC 工具召回 100% vs ReAct 94.1%，平均工具调用 9.4 vs 4.45 次，P95 22.1s vs 24.5s。为减少双引擎维护成本，最终只保留 **Function Calling**（分支 `refactor/fc-only`），响应里的 `engine` 字段固定为 `"fc"`；历史对照数据保留在 `eval/` 中作为演进证据。

**⑧ 检索三模式：keyword / vector / hybrid，用评测集说话**

`/api/rag/search` 支持 `mode=keyword`（Jieba 分词 + 加权打分 + 覆盖度加成）、`mode=vector`（通义 embedding + Redis Stack HNSW）、`mode=hybrid`（两路 RRF 融合）。20 题评测集（`eval/`）支持三模式对照：早期 6 篇种子文档的小库实测 keyword 已接近上限，向量检索没有带来 B 档提升且平均耗时从 9ms 涨到 132ms（在线 embedding 调用）——这是"先度量再改架构"的证据（评测基线是当时的 6 篇种子库；随后 `knowledge/` 已新增 12 篇短链真实运维手册，共 18 篇文档）。向量不可用时自动回退 keyword。

---

## 快速开始

### 前置要求

| 依赖 | 版本 | 是否必须 |
|---|---|---|
| JDK | 21+（开发用 23） | ✅ 必须 |
| Maven | 3.6+ | ✅ 必须 |
| Node.js | 18+ | 可选（仅离线 Mock 大模型需要） |
| Docker | 任意 | 可选（仅"完整模式"起 Nacos/MySQL 需要） |
| DeepSeek API Key | — | 可选（不配则用内置 Mock 大模型演示） |

### 方式一：零依赖快速体验（推荐）

不需要 Docker、Nacos、MySQL、甚至不需要 API Key：

```bash
git clone <repo-url> && cd agent_cloud
mvn clean package -DskipTests

# Windows：双击 scripts\demo.cmd，或执行
.\scripts\demo.cmd -Llm mock
```

脚本会自动构建、启动 4 个服务 + Mock 大模型，并跑完 9 步演示（含完整 Function Calling 循环和 SSE 流式输出）。

### 方式二：接入真实大模型

```powershell
# 1. 配置 Key（Windows PowerShell）
$env:DEEPSEEK_API_KEY="sk-你的key"

# 2. 跑完整演示（真实多轮推理）
.\scripts\demo.cmd
```

> 也可以只启动服务，自己用 curl 调：见下方接口文档。
> API Key 通过环境变量注入，**不要写进 `application.yml`**（`.gitignore` 已忽略密钥文件）。

### 方式三：完整微服务形态（Nacos 服务发现 + MySQL）

```bash
# 需要 Docker Desktop
.\scripts\demo.cmd -Mode full
```

脚本会启动 Nacos 3.0.3 与 MySQL 8，四个服务走 `lb://` 服务发现。
> Nacos 控制台被映射到 **8090**（Nacos 3.x 控制台默认 8080，会和网关端口冲突）。
> 已有原生 Nacos/MySQL 的话，加 `-SkipInfra` 跳过 Docker。

### 演示脚本的其他用法

```powershell
.\scripts\demo.cmd -Llm skip        # 不调大模型，只看网关鉴权/限流/工具链路
.\scripts\demo.cmd -KeepRunning     # 演示完不停止服务（方便继续用 IDEA 调试）
.\scripts\demo.cmd -Stop            # 停止服务
```

> **Windows 提示**：执行策略默认禁止运行 `.ps1`，用 `demo.cmd` 包装器（内部 `-ExecutionPolicy Bypass`）；
> 它还会自动 `chcp 65001` 避免中文乱码。细节见 [scripts/demo.ps1](scripts/demo.ps1) 头部注释。

### 方式四：Docker Compose 一键基础设施（可选）

仓库根目录提供 `docker-compose.yml` 模板，一条命令拉起 Nacos 3.2.4 + MySQL 8 + Redis Stack：

```bash
docker compose up -d
```

| 组件 | 端口 | 说明 |
|---|---|---|
| Nacos | 8848 / 9848 / 9849，控制台 8088 | 3.x 默认鉴权，账号密码 `nacos / nacos`；控制台映射到 8088，避免和网关 8080 冲突 |
| MySQL | 3306 | 库名 `ops_knowledge`（rag-service 会自动建库），root 密码取 `.env` 的 `MYSQL_ROOT_PASSWORD`，默认 `root` |
| Redis Stack | 6379 | 带 RediSearch 模块，供 rag-service 的向量索引使用 |

> 模板未在开发机 Docker 上实测（开发机没装 Docker），首次使用请先用 `docker compose ps` 和容器日志确认；已有原生 Nacos/MySQL/Redis 时不需要它。
> 复制 `.env.example` 为 `.env` 后可改密码，`.env` 已被 `.gitignore` 忽略。

---

## 接口文档

所有接口统一从网关 `http://127.0.0.1:8080` 进入，需要携带 token（默认 `demo-token-123`）：

```bash
# 请求头方式
curl -H "Authorization: Bearer demo-token-123" ...

# 查询参数方式（SSE / 浏览器 EventSource 场景必须用这种）
curl "...?token=demo-token-123"
```

| 接口 | 方法 | 说明 |
|---|---|---|
| `/api/agent/diagnose` | POST | **核心接口**：自然语言提问 → 诊断报告 + 完整推理轨迹（原生 Function Calling） |
| `/api/agent/diagnose/stream` | POST | 同上，**SSE 流式返回**（边推理边推送） |
| `/api/agent/tools` | GET | 查看智能体已注册的工具（工具注册表可视化） |
| `/api/agent/tools/{name}/invoke` | POST | **单独执行工具**（不调用大模型，用于验证 Feign 链路） |
| `/api/logs/search` | POST | 日志检索（服务名 / 级别 / 关键字 / 时间窗口） |
| `/api/rag/search` | POST | 知识库三模式检索：`query` + `mode=keyword\|vector\|hybrid` → 结构化文档 + 命中片段 |
| `/api/rag/reindex` | POST | 重建向量索引（启动时自动建一次，也可手动触发） |
| `/api/rag/documents` | POST | 单篇导入/更新知识库文档（Markdown 约定格式，落库后自动重建向量索引） |
| `/api/rag/import` | POST | 扫描 `knowledge/` 目录批量导入 Markdown 运维手册（启动时也会自动执行一次） |

**数据源（默认可直接跑，也支持真实数据）**

- 日志：`log-service` 支持 `LOG_SOURCE=mock`（内存模板合成，默认）和 `LOG_SOURCE=file`（读取被监控短链接项目的真实日志文件 `SHORTLINK_LOG_FILE`，默认 `../short-link/logs/shortlink.log`）；被监控项目的 `logging.file.name` 已配置为 `logs/shortlink.log`，行格式与本项目解析器对齐。
  - 知识库：`rag-service` 启动时自动执行 `schema.sql/data.sql`（6 篇种子文档），并可从 `knowledge/` 目录导入 Markdown 运维手册（`# 标题` + `分类:` + `关键词:` + `## 现象/根因/处置`）。当前 `knowledge/` 有 12 篇短链服务真实运维手册（覆盖 Redisson 锁超时、布隆过滤器穿透、雪花 ID 时钟回拨、创建限流、MQ 幂等、统计同步、过期清理、虚拟线程 pinning、Redis 统计内存、DLQ 等），导入后共 18 篇文档；支持 `POST /api/rag/documents` 单篇导入与 `POST /api/rag/import` 目录导入，导入后自动重建向量索引。

**调用示例**

```bash
# 1. 完整的 Function Calling 诊断
curl -X POST http://127.0.0.1:8080/api/agent/diagnose \
  -H "Authorization: Bearer demo-token-123" \
  -H "Content-Type: application/json" \
  -d '{"conversationId":"demo-001","question":"帮我查短链接服务最近5分钟报错，定位根因"}'

# 2. 工具自检（零 token 成本，排查 Agent 问题第一步）
curl -X POST http://127.0.0.1:8080/api/agent/tools/search_logs/invoke \
  -H "Authorization: Bearer demo-token-123" \
  -H "Content-Type: application/json" \
  -d '{"serviceName":"shortlink-service","level":"WARN","minutes":10,"limit":3}'

# 3. SSE 流式诊断
curl -N -X POST "http://127.0.0.1:8080/api/agent/diagnose/stream?token=demo-token-123" \
  -H "Content-Type: application/json" \
  -d '{"conversationId":"demo-002","question":"短链接服务为什么大量 500？"}'

# 4. 知识库三模式检索
curl -X POST "http://127.0.0.1:8080/api/rag/search" \
  -H "Authorization: Bearer demo-token-123" \
  -H "Content-Type: application/json" \
  -d '{"query":"连接池 超时","mode":"hybrid","limit":3}'
```

**SSE 事件格式**

```
event: start      data: {"conversationId":"...","tools":["search_logs","search_knowledge"]}
event: round      data: {"round":1,"llmMs":3210}
event: token      data: 我先查一下最近...          ← 模型原始输出增量（做打字机效果）
event: step       data: {"step":1,"thought":"...","action":"search_logs","observation":"...","llmMs":3210,"toolMs":12,"toolSuccess":true}
event: tool_start data: {"round":1,"tool":"search_logs","input":"{...}"}
event: tool_end   data: {"round":1,"tool":"search_logs","costMs":12,"success":true}
event: done       data: {"engine":"fc","status":"FINISHED","answer":"## 一、故障现象...","usage":{...},"toolInvocations":[...],"trace":[...]}
event: error      data: {"message":"诊断执行失败：..."}
```

**诊断响应结构**

```json
{
  "conversationId": "demo-001",
  "question": "帮我查短链接服务最近5分钟报错，定位根因",
  "engine": "fc",
  "status": "FINISHED",
  "answer": "## 一、故障现象 ... ## 四、处理建议",
  "steps": 4,
  "elapsedMs": 16820,
  "usage": { "promptTokens": 8821, "completionTokens": 2878, "totalTokens": 11699 },
  "toolInvocations": [
    { "name": "search_logs", "costMs": 222, "success": true }
  ],
  "trace": [
    {
      "step": 1,
      "thought": "先查看短链接服务最近5分钟的ERROR日志，定位最严重的异常现象",
      "action": "search_logs",
      "actionInput": "{\"level\":\"ERROR\",\"minutes\":5}",
      "observation": "【日志检索结果】命中 14 条 ...",
      "llmMs": 531,
      "toolMs": 222,
      "toolSuccess": true
    }
  ]
}
```

> `trace` 是本项目的核心价值之一：**结论可审计**——用户能自己判断这个结论站不站得住脚。

**时间统计与结构化结果**

- 每个 `AgentStep` 带 `llmMs`（本轮大模型耗时）、`toolMs`（工具执行耗时）、`toolSuccess`；工具调用汇总在 `toolInvocations`；
- `usage` 汇总整个请求的 prompt/completion/total tokens（流式时按每次 LLM 调用的最后一个非空 usage chunk 累计）；
- `engine` 固定为 `"fc"`（保留字段兼容旧客户端与报告）；
- SSE 额外推送 `round` / `tool_start` / `tool_end` 事件，`done` 事件内含完整结构化结果；
- `eval/run-eval.ps1` 会自动统计平均 Token、平均 LLM 耗时、平均工具耗时（FC 并行工具按 step 去重 LLM 耗时）。

## 演示页、OpenAPI 与健康检查

- **零构建演示页**：agent-core 直接托管静态页面，启动后访问 `http://127.0.0.1:8081/`——输入问题，实时看到 token 流式输出、`round / tool_start / tool_end / step` 时间线和最终统计（状态 / 轮次 / 总耗时 / Token / TraceId）。页面直连 agent-core（8081），不走网关，方便本地演示。
- **OpenAPI / Swagger UI**：agent-core / log-service / rag-service 均引入 `springdoc-openapi-starter-webmvc-ui`（3.0.0，适配 Spring Boot 4），分别访问 `http://127.0.0.1:8081/swagger-ui.html`、`8082`、`8083`；OpenAPI JSON 在 `/v3/api-docs`。网关只代理 `/api/**`，所以 Swagger 直接走服务端口。
- **Actuator 健康检查**：四个服务均暴露 `/actuator/health`（`health,info,metrics`），网关 `/actuator/health` 走白名单无需 token；`/actuator/metrics` 需要 token。
- **分布式 traceId**：所有服务接受/生成请求头 `X-Trace-Id`，写入 MDC 并出现在日志 `%X{traceId:-}` 以及 `DiagnoseResponse.traceId` / SSE `start` 事件；Feign 调用通过 `FeignTraceConfig` 透传给下游。

---

## 项目结构

```
agent_cloud/
├── pom.xml                     父 POM：聚合 + 四件套版本统一管理
├── docker-compose.yml          Nacos / MySQL / Redis Stack 一键基础设施模板
├── .env.example                compose 与环境变量示例（复制为 .env）
├── knowledge/                  Markdown 运维手册（启动时自动导入 rag-service）
├── eval/                       20 题评测集、run-eval.ps1、各次评测报告
├── gateway/                    8080  API 网关（路由 / 限流 / 鉴权 / SSE 透传）
│   └── src/main/java/.../gateway/filter/
│       ├── TokenAuthFilter.java        简易 Token 鉴权
│       ├── RateLimitFilter.java        内存令牌桶限流
│       └── TraceIdFilter.java          分布式 traceId 写入/透传
│   └── src/test/.../GatewayFiltersTest 鉴权 + 限流单元测试
├── agent-core/                 8081  智能体核心
│   └── src/main/java/.../core/
│       ├── agent/FcAgent.java          ★ Function Calling 主循环（项目最核心的类）
│       ├── agent/ToolRegistry.java     工具注册表
│       ├── agent/OpsTool.java          工具抽象接口（扩展点）
│       ├── agent/OpsToolCallback.java  工具适配为 Spring AI ToolCallback
│       ├── agent/UsageCounter.java      Token 用量统计
│       ├── tool/                       两个工具实现
│       ├── feign/                      Feign 客户端（服务发现远程调用）
│       ├── memory/ConversationMemory   对话记忆
│       └── controller/AgentController  4 个对外接口（含 SSE）
│   ├── src/main/resources/static/index.html   零构建 SSE 演示页
│   └── src/test/java/.../      单元测试（ToolRegistry / FcAgent / ContextTrimmer / RetryPolicy / ConversationMemory）
├── log-service/                8082  日志检索（mock / file 两种来源）
│   └── src/test/java/.../      FileLogRepositoryTest
├── rag-service/                8083  知识库检索（keyword / vector / hybrid 三模式 + Markdown 导入）
│   └── src/test/java/.../      KnowledgeSearchServiceTest
├── scripts/                          demo.ps1 / demo.cmd 端到端演示脚本
└── tools/mock-llm/                   离线 Mock 大模型（零成本排练）
```

---

## 技术栈

| 组件 | 版本 |
|---|---|
| Spring Boot | 4.0.10 |
| Spring Cloud | 2025.1.5 |
| Spring Cloud Alibaba | 2025.1.0.0 |
| Spring AI | 2.0.3（`spring-ai-starter-model-openai`、`spring-ai-starter-vector-store-redis`） |
| Nacos | Server 3.2.4（本地实测；客户端由 SCA 2025.1.0.0 管理） |
| 大模型 | DeepSeek `deepseek-flash`（OpenAI 兼容协议） |
| Embedding | 通义 `qwen3.7-text-embedding`（dim 2048，OpenAI 兼容协议） |
| 向量库 | Redis Stack（RediSearch HNSW，`spring-ai-starter-vector-store-redis` 2.0.3；`jedis.version` 覆盖为 7.4.1，并指定 `spring.data.redis.client-type=jedis`） |
| 数据库 | MySQL 8（生产路径）/ H2 内存库（演示兜底） |
| JDK | 编译目标 21 |

> **版本对应关系**（面试高频）：Boot 4.0.x ←→ Cloud 2025.1.x ←→ SCA 2025.1.0.0 ←→ Spring AI 2.0.x，
> 四者必须在同一条"代际线"上，跨代际混用基本起不来。SCA 2025.1.0.0 对齐 Boot 4.0.x，升 Boot 4.1+ 需重新确认 SCA 兼容性。

---

## 实测数据

| 指标 | 实测值 |
|---|---|
| Function Calling 推理轮次 | 4 轮（ERROR 日志 → WARN 日志 → 知识库 → 报告） |
| 端到端耗时 | 17.0 秒（其中生成 3474 字报告约 13 秒） |
| 报告篇幅 | 3474 字，含 7 行证据链表格 + 具体日志时间戳 + 知识库文档引用 |
| 工具调用次数 | 3 次（全部走 Feign 远程调用） |
| SSE 首字节 TTFB | 446 ms |
| SSE token 事件数 | 2127 个 / 累计 4431 字符 |
| 限流（桶容量 10、每秒补 5） | 连续 14 个请求 → 放行 10、429 拒绝 4；间隔 3 秒后恢复放行 10 |
| 四个服务启动耗时 | 每个 3~4 秒 |
| FC 引擎（同步，真实 DeepSeek） | 6 轮 / 13 次工具调用（原生并行）/ 33.4s / 报告 8117 字 |
| ReAct 引擎（同步，同一问题，历史双引擎对照） | 6 轮 / 6 次工具调用 / 16.3s / 报告 4664 字 |
| 检索三模式（20 题 · B 档用户原句） | keyword hit@1 93.8% / 9.1ms；vector 93.8% / 132.2ms；hybrid 93.8% / 144.4ms（A 档均 100%） |
| 工具超时 / 不可用边界 | 超时 15.06s / 连接拒绝 0.02s，均 HTTP 200 + 错误 Observation；日志服务挂掉时真实诊断 5 轮 23.4s 仍 `FINISHED`，报告如实说明「日志不可用」 |
| 负样本拒答（天气） | 1 轮 / 2.4s / 0 次工具调用，明确说明无法获取实时气象数据 |
| max-steps=1 强制收敛 | FC 2 轮 12.1s 4398 字，`MAX_STEPS_REACHED`；历史 ReAct 2 轮 12.4s 3753 字（详见 `eval/boundary-test.md`） |

---

## 自动化测试

不需要 Nacos / MySQL / LLM API Key，全部用假实现或内存数据：

```bash
mvn -B test
```

共 31 个单元测试：agent-core 20（ToolRegistry 5 / FcAgent 5 / ConversationMemory 3 / ContextTrimmer 4 / RetryPolicy 3）、gateway 5、log-service 3、rag-service 3。
覆盖点：

- `FcAgentTest`：脚本化假 ChatModel 驱动完整 Function Calling 循环（工具调用 → 最终结论、max-steps=1 强制收敛、未知工具错误 Observation、可重试异常重试成功、总超时）；
- `ContextTrimmerTest`：按 token 预算裁剪历史、保留 System 与首个 User、tool_calls 与 ToolResponse 成组不拆；
- `RetryPolicyTest`：可重试异常判断（超时/IO/限流）、不可重试异常、嵌套 cause；
- `ToolRegistryTest`：注册 / 执行 / 耗时 / 异常转 Observation / 重复工具名 fail-fast / 适配为 ToolCallback；
- `GatewayFiltersTest`：401、Bearer、`?token=`、OPTIONS 与白名单、令牌桶 burst 后 429 + Retry-After；
- `FileLogRepositoryTest`：主行 + 续行堆栈 + traceId 解析、关键词大小写无关、服务过滤、文件缺失；
- `KnowledgeSearchServiceTest`：keyword 打分排序、Redis 文档优先、空查询返回提示。

---

## 已知局限与 TODO

**主动列出来，比被面试官问出来好**（每条都对应代码里已预留的扩展点）：

- [ ] **限流是进程内的**，网关多实例部署时放行量会翻倍 → 换 Redis + Lua 或 Sentinel
- [ ] **对话记忆在 JVM 内存里**，水平扩容后会话会漂移 → 换 Redis（`ConversationMemory` 接口已隔离）
- [~] **可观测性**：已有每步 LLM/工具耗时（`trace.llmMs/toolMs/toolSuccess`）、token 用量（`usage`，eval 汇总 `avgTokens/avgLlmMs/avgToolMs`）、工具调用明细（`toolInvocations`）、分布式 traceId（网关 `X-Trace-Id` → 下游 MDC → Feign 透传，日志 pattern 带 `%X{traceId:-}`，`DiagnoseResponse.traceId`）与 Actuator 健康检查（四服务 `/actuator/health`，网关白名单放行）；还没有 Micrometer 指标、SkyWalking APM、SSE 心跳 → 下一步 Micrometer Tracing / SkyWalking
- [~] **超时/重试/上下文裁剪/背压已实现，熔断未做**：`FcAgent` 支持总超时（默认 60s）、模型调用重试（3 次指数退避）、上下文裁剪（12000 tokens / 保留最近 8 条消息）与有界线程池背压（满队列返回 429 `RATE_LIMITED`）；Feign 工具异常仍转错误 Observation 回灌（超时 15.06s / 连接拒绝 0.02s，日志挂掉时 5 轮 23.4s 仍 FINISHED）；仍缺 Resilience4j/Sentinel 熔断、同参工具去重与 token 费用预算 → 见 `eval/boundary-test.md`
- [ ] **关键词召回用 `LIKE '%x%'`**，无法走索引，文档量上万会成瓶颈（已加向量 + 混合检索，仍缺 Rerank / ES）
- [x] **效果评估**：`eval/` 已有 20 题评测集（检索 hit@1/hit@3/MRR/P95 + e2e 工具选择/轮数/延迟/平均 Token/平均 LLM 耗时/平均工具耗时），支持三模式 + 历史双引擎对照数据 + 失败边界实验（`eval/boundary-test.md`）；当前代码仅保留 Function Calling → 待补：真实 ELK 数据
- [ ] **没有契约测试** → 服务间靠 JSON 字段约定，已提供 OpenAPI 文档（springdoc），生产应上 Spring Cloud Contract 或 OpenAPI 生成代码

---

## 踩坑记录（真实，附报错原文）

完整版（14 条）见本地 `docs/面试追问手册.md` 第七章，这里列 3 条最有代表性的：

**1. jar 打出来了但 `java -jar` 报"没有主清单属性"**
只 `import spring-boot-dependencies` BOM 而不继承 `spring-boot-starter-parent` 时，
**`repackage` 执行目标不会自动绑定**——它才是把普通 jar 变成可执行 fat jar 的那一步。

**2. 中文占位 API Key 导致 `invalid header value`（只在 SSE 路径暴露）**
`api-key` 最终作为 HTTP 请求头 `Authorization` 的值发出，而 **HTTP 头不允许非 ASCII 字符**。
同步接口用的是 RestClient（宽松），流式接口用的是 WebClient（严格），所以这个 Bug 只在流式路径炸，
排查时极易被误导成"网络问题"。**教训：同一个配置项经过不同底层客户端可能表现不同。**

**3. 推理模型的 `reasoning_content` 吃掉 `max-tokens` 预算**
`deepseek-flash` 是推理模型，会先输出思考过程，而**推理 token 同样占用 `max-tokens`**。
用 `max_tokens: 1` 探测时 `content` 是空字符串。模型输出（工具调用参数/报告文本），
预算不够就会被截断 → 解析失败。**所以 `max-tokens` 必须给足（本项目 4096）。**

---

## 文档

面试准备的两篇长文档（`面试讲解稿.md` 五分钟自述稿 + `面试追问手册.md` 60+ 追问答法）
**只保留在本地 `docs/` 目录，不随仓库发布。**

代码相关的说明全部在本 README 内：架构与数据流见「架构总览」，逐行链路见「核心实现」，选型对照见「技术栈」。

---

## 附：这个项目没有做什么

为了保持"学习演示项目"的简洁性，以下**刻意没有引入**（都已想清楚替代方案）：

Mock ES 而非真 ELK · 向量检索走 Redis Stack（可关闭，失败回退关键词）· 内存记忆而非 Redis ·
自研令牌桶而非 Sentinel · 无分布式事务（链路全只读）· 无 Seata/RocketMQ/MyBatis。

**"知道自己没做什么、以及为什么不做"，和"做了什么"同样重要。**
