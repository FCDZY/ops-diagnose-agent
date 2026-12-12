/**
 * Mock 大模型（OpenAI 兼容的 /v1/chat/completions）—— 离线演示用，不参与项目构建
 *
 * 为什么需要它？
 *   1. 没有有效的大模型 API Key 时，仍然能完整演示 ReAct 循环、工具调用、SSE 流式输出；
 *   2. 面试前反复排练演示流程时，不用烧 token；
 *   3. 排查问题时可以把变量隔离掉：如果 Mock 下流程正常、真实模型下不正常，
 *      那问题一定在"模型输出格式/网络/鉴权"，而不在 Agent 自己的代码里。
 *
 * 它扮演一个"会做 ReAct 的模型"：根据收到的消息里已经有几条 Observation 决定下一步，
 * 走完「查 ERROR 日志 → 查 WARN 找上游线索 → 查知识库 → 出报告」四轮。
 *
 * 启动：node mock-llm.js        （监听 127.0.0.1:18080）
 */
const http = require('http');

const PORT = Number(process.env.MOCK_LLM_PORT || 18080);

/** 最终诊断报告（故意写长一点，方便观察 SSE 逐字流式效果） */
const FINAL_REPORT = `## 一、故障现象
- 短链接服务最近 10 分钟出现大量 ERROR：\`HikariPool-1 - Connection is not available, request timed out after 30000ms\`
- 同时刻接口 \`POST /api/shortlink/create\` 返回 500，耗时约 30 秒（与连接超时时间一致）

## 二、根因分析
根因是 **数据库连接池被长期占用导致耗尽**，而不是数据库本身宕机。证据链显示故障最早从缓存层开始：
1. \`Redis 命令超时 timeout=2000ms\`（WARN）是最早出现的信号；
2. 缓存超时后请求穿透到 MySQL，连接被长时间持有，\`HikariPool waiting\` 从 8 一路涨到 17；
3. 连接池 active 达到 maximumPoolSize=20，新请求获取连接超时，抛出 SQLTransientConnectionException；
4. 异常向上冒泡，接口统一返回 500。

## 三、证据链
| 时间 | 级别 | 线程 | 关键内容 |
| --- | --- | --- | --- |
| 12:34:59 | WARN | lettuce-nioEventLoop-4-1 | Redis 命令超时 command=GET key=shortlink:code:0fLIOv timeout=2000ms |
| 12:35:19 | WARN | HikariPool-1 housekeeper | Pool stats (total=20, active=20, idle=0, waiting=17) |
| 12:35:19 | ERROR | http-nio-8081-exec-7 | 创建短链失败 cause=SQLTransientConnectionException |
| 12:35:19 | ERROR | http-nio-8081-exec-9 | POST /api/shortlink/create 响应状态=500 cost=30033ms |

知识库依据：《数据库连接池耗尽（HikariPool Connection is not available）》、《Redis 命令超时（缓存抖动把数据库拖垮）》

## 四、处理建议
**立即止血**
1. 定位长时间占用连接的会话：\`SHOW PROCESSLIST\`，重点看 Time 很大且未提交的事务；
2. 临时把 HikariCP \`maximumPoolSize\` 调大，同时把 \`connectionTimeout\` 调小，让故障快速暴露而不是无限堆积；
3. 给 Redis 客户端加命令超时与降级兜底，避免缓存抖动级联到数据库。

**长期优化**
1. 排查 \`@Transactional\` 是否包住了远程调用，把 IO 操作移出事务边界；
2. Redis 侧：\`slowlog get\` 与 \`--bigkeys\` 排查慢命令和大 key，缓存过期时间加随机抖动防雪崩；
3. 数据库侧：核对慢查询日志，给相关 SQL 补索引；
4. 容量估算：所需连接数 ≈ QPS × 单次平均耗时(秒) × 1.3。`;

/** 依据"已收到几条 Observation"决定这一轮的动作，模拟真实模型的推理节奏 */
function decide(messages) {
  const observations = messages.filter(
    (m) => m.role === 'user' && typeof m.content === 'string' && m.content.includes('Observation（工具')
  ).length;

  if (observations === 0) {
    return {
      thought: '用户反馈短链接服务最近报错，我先查 ERROR 级别日志确认故障现象。',
      action: 'search_logs',
      actionInput: { serviceName: 'shortlink-service', level: 'ERROR', minutes: 5, limit: 5 },
    };
  }
  if (observations === 1) {
    return {
      thought: 'ERROR 日志显示 HikariPool 连接池耗尽。根因可能在上游，我再查 WARN 级别找更早的线索。',
      action: 'search_logs',
      actionInput: { serviceName: 'shortlink-service', level: 'WARN', minutes: 10, limit: 5 },
    };
  }
  if (observations === 2) {
    return {
      thought: '发现 Redis 命令超时且连接池 waiting 持续上涨，这解释了连接为什么被占满。去知识库查标准处置方案。',
      action: 'search_knowledge',
      actionInput: { query: '数据库连接池 超时 Redis', limit: 2 },
    };
  }
  return {
    thought: '证据链已经完整：Redis 超时是上游诱因，连接池耗尽是对外表现。现在输出最终诊断报告。',
    finalAnswer: FINAL_REPORT,
  };
}

const countObservations = (messages) =>
  messages.filter(
    (m) => m.role === 'user' && typeof m.content === 'string' && m.content.includes('Observation（工具')
  ).length;

const server = http.createServer((req, res) => {
  if (!req.url.startsWith('/v1/chat/completions')) {
    res.writeHead(404, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ error: { message: 'not found, only /v1/chat/completions is supported' } }));
    return;
  }

  let body = '';
  req.on('data', (c) => (body += c));
  req.on('end', () => {
    let payload = {};
    try {
      payload = JSON.parse(body);
    } catch (e) {
      /* 忽略：走默认逻辑 */
    }
    const messages = payload.messages || [];
    const decision = decide(messages);
    const content = decision.finalAnswer
      ? JSON.stringify({ thought: decision.thought, finalAnswer: decision.finalAnswer })
      : JSON.stringify({ thought: decision.thought, action: decision.action, actionInput: decision.actionInput });

    console.log(
      `[mock-llm] messages=${messages.length}, 已有Observation=${countObservations(messages)}, ` +
        `stream=${!!payload.stream} -> ${decision.finalAnswer ? 'finalAnswer' : 'action=' + decision.action}`
    );

    if (payload.stream) {
      // 流式：按 OpenAI 的 SSE 分片格式逐块吐，每块 16 字符、间隔 25ms，制造可见的打字机效果
      res.writeHead(200, {
        'Content-Type': 'text/event-stream; charset=utf-8',
        'Cache-Control': 'no-cache',
        Connection: 'keep-alive',
      });
      const base = { id: 'chatcmpl-mock', object: 'chat.completion.chunk', created: 1700000000, model: 'mock-model' };
      const send = (delta, finish) =>
        res.write(
          `data: ${JSON.stringify({ ...base, choices: [{ index: 0, delta, finish_reason: finish || null }] })}\n\n`
        );

      send({ role: 'assistant', content: '' });
      const chunks = content.match(/[\s\S]{1,16}/g) || [];
      let i = 0;
      const timer = setInterval(() => {
        if (i >= chunks.length) {
          clearInterval(timer);
          send({}, 'stop');
          res.write('data: [DONE]\n\n');
          res.end();
          return;
        }
        send({ content: chunks[i++] });
      }, 25);
    } else {
      res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' });
      res.end(
        JSON.stringify({
          id: 'chatcmpl-mock',
          object: 'chat.completion',
          created: 1700000000,
          model: 'mock-model',
          choices: [{ index: 0, message: { role: 'assistant', content }, finish_reason: 'stop' }],
          usage: { prompt_tokens: 100, completion_tokens: 50, total_tokens: 150 },
        })
      );
    }
  });
});

server.listen(PORT, '127.0.0.1', () => {
  console.log(`[mock-llm] Mock 大模型已启动: http://127.0.0.1:${PORT}/v1/chat/completions`);
});
