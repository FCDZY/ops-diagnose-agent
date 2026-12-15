package com.aicoding.opsagent.log.service;

import com.aicoding.opsagent.log.dto.LogEntry;
import com.aicoding.opsagent.log.dto.LogQueryRequest;
import com.aicoding.opsagent.log.dto.LogSearchResult;
import com.aicoding.opsagent.log.repository.LogSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 日志检索业务层。
 *
 * <p>这一层只做三件"业务规则"性质的事，不碰数据细节：
 * <ol>
 *   <li><b>参数规整与兜底</b>：默认时间窗口、limit 上限保护、时间区间纠偏。</li>
 *   <li><b>调用仓储层</b>：真实项目里就是 ES 查询。</li>
 *   <li><b>组装对 Agent 友好的返回值</b>：尤其是"查不到时该往哪走"的引导语。</li>
 * </ol>
 *
 * <p>面试点：为什么 limit 要由服务端强限制？
 * 因为调用方是 LLM，它可能填 limit=100000。日志会全部塞进模型的上下文，
 * 既烧 token 又会让模型"迷失在中间"（Lost in the Middle 现象），诊断质量反而下降。
 * 这是典型的"服务端要为大模型的输入负责"。
 */
@Service
public class LogQueryService {

    private static final Logger log = LoggerFactory.getLogger(LogQueryService.class);

    /** 未指定时间范围时的默认查询窗口：最近 10 分钟（故障排查最常用的窗口） */
    private static final int DEFAULT_MINUTES = 10;

    /** 单次返回条数上限，超出直接截断 */
    private static final int MAX_LIMIT = 200;

    /** 单次查询允许的最大时间跨度：24 小时，再大就相当于全量扫描了 */
    private static final int MAX_WINDOW_HOURS = 24;

    private static final DateTimeFormatter DISPLAY_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 统一依赖 LogSource 抽象，具体是 mock 还是真实文件由配置决定 */
    private final LogSource logSource;

    public LogQueryService(LogSource logSource) {
        this.logSource = logSource;
        log.info("日志服务启动，当前数据源：{}，可检索服务：{}", logSource.sourceName(), logSource.knownServices());
    }

    /**
     * 执行日志检索。
     *
     * @param request 检索条件（允许为 null，表示"什么都不传"，此时按默认规则查最近 10 分钟全部服务）
     */
    public LogSearchResult search(LogQueryRequest request) {
        long begin = System.currentTimeMillis();

        LogQueryRequest req = request != null ? request : new LogQueryRequest(null, null, null, null, null, null, null);

        // ---------- 1. 计算时间窗口 ----------
        // 结束时间：没给就用当前时间
        LocalDateTime end = req.endTime() != null ? req.endTime() : LocalDateTime.now();
        // 开始时间：优先用显式 startTime；否则用 minutes 往前推；都没给就默认 10 分钟
        LocalDateTime start;
        if (req.startTime() != null) {
            start = req.startTime();
        } else {
            int minutes = (req.minutes() != null && req.minutes() > 0) ? req.minutes() : DEFAULT_MINUTES;
            // 跨度保护：最多往前 24 小时
            start = end.minusMinutes(Math.min(minutes, MAX_WINDOW_HOURS * 60L));
        }
        // 区间纠偏：万一调用方把 start/end 传反了，直接交换，而不是返回空结果让模型困惑
        if (start.isAfter(end)) {
            LocalDateTime tmp = start;
            start = end;
            end = tmp;
        }

        // ---------- 2. 规整过滤条件 ----------
        int limit = (req.limit() != null && req.limit() > 0) ? Math.min(req.limit(), MAX_LIMIT) : 50;

        // ---------- 3. 查询（当前是 Mock ES，换成真 ES 时这一行替换成 ES 客户端调用）----------
        List<LogEntry> logs = logSource.search(
                req.serviceName(), req.level(), req.keyword(), start, end, limit);

        long tookMs = System.currentTimeMillis() - begin;

        // ---------- 4. 组装返回，并给 Agent 留"下一步怎么走"的提示 ----------
        String tip = buildTip(req, logs);

        return new LogSearchResult(
                req.serviceName(),
                start.format(DISPLAY_FORMATTER),
                end.format(DISPLAY_FORMATTER),
                tookMs,
                logs.size(),
                tip,
                logs);
    }

    /**
     * 生成给智能体的引导语。
     *
     * <p>这是本服务"为 Agent 而设计"的地方：工具返回空结果时，
     * 如果不给方向，ReAct 循环里的模型很可能用同样的参数再问一遍（死循环浪费 token）。
     * 所以直接把下一步建议写进返回值里 —— 相当于人和人协作时，对方说"没查到"后面会补一句"你要不要试试别的条件"。
     */
    private String buildTip(LogQueryRequest req, List<LogEntry> logs) {
        if (!logs.isEmpty()) {
            return null;
        }
        List<String> services = logSource.knownServices();
        // 情况一：服务名根本不存在 —— 直接把可选值列出来
        if (req.serviceName() != null && !req.serviceName().isBlank()
                && services.stream().noneMatch(s -> s.equalsIgnoreCase(req.serviceName()))) {
            return "服务名 '" + req.serviceName() + "' 不在采集范围内，当前可检索的服务有：" + services
                    + "。请用其中之一重新查询。";
        }
        // 情况二：条件太严 —— 建议放宽
        return "该时间窗口内没有匹配日志。可尝试：1) 去掉 level/keyword 过滤条件；"
                + "2) 把 minutes 调大（如 30 或 60）；3) 确认 serviceName 是否正确。"
                + "当前可检索的服务有：" + services + "。";
    }
}
