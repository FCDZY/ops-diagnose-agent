package com.aicoding.opsagent.log.repository;

import com.aicoding.opsagent.log.dto.LogEntry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 【Mock ES】日志仓储层 —— 用内存模拟 Elasticsearch 的检索行为。
 *
 * <p><b>为什么这么设计？</b>
 * 真实项目里日志链路是：短链接服务用 Logback 打日志 → Filebeat 采集 → Logstash 解析 → 写入 ES →
 * 本服务用 ES Java API Client 发 bool query 检索。
 * 为了不把时间花在搭 ELK 上，这里用一个模拟实现顶替 ES，但做到两件事：
 * <ol>
 *   <li><b>行为一致</b>：按服务名/级别/关键字过滤 + 时间范围 + limit + 耗时统计 + 按时间倒序，
 *       和 ES bool query 的语义完全对应。</li>
 *   <li><b>可替换</b>：上层（Service/Controller/Feign 契约）只依赖这个类的方法签名，
 *       换成真实 ES 时只改这一个文件。</li>
 * </ol>
 *
 * <p><b>数据怎么来的？</b>
 * 用"日志模板 + 打印周期"合成：每条模板代表一类会周期性出现的日志。
 * 查询时按请求的时间窗口，在窗口内按周期铺开生成日志点。
 * 这样不管你查"最近 5 分钟"还是"最近 3 小时"，都能拿到合理的数据，
 * 不像固定数据集那样查两次就穿帮。
 *
 * <p><b>内置的故障剧本</b>（演示 Agent 诊断用的，故意埋了一条因果链）：
 * <pre>
 *   Redis 命令超时(WARN)  →  数据库连接池被拖满 waiting 上升(WARN)
 *                        →  获取连接超时(SQLTransientConnectionException, ERROR)
 *                        →  接口返回 500(ERROR)
 * </pre>
 * 智能体查日志时如果只看 ERROR 会漏掉前面的 WARN 线索，
 * 这正是"要不要先查 WARN 再查 ERROR"这类推理存在的意义，也是本项目的演示看点。
 */
@Repository
@ConditionalOnProperty(name = "ops-agent.log.source", havingValue = "mock", matchIfMissing = true)
public class MockEsLogRepository implements LogSource {

    /** 日志时间格式：yyyy-MM-dd HH:mm:ss.SSS（和真实日志文件里的格式保持一致） */
    private static final DateTimeFormatter TIME_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    /** 单次查询最多扫描生成的日志条数，防止时间窗口开得过大导致内存爆炸（对应 ES 的 index.max_result_window 保护） */
    private static final int MAX_SCAN = 4000;

    /**
     * 日志模板（相当于 ES 里已经索引好的那批数据）。
     *
     * @param serviceName   服务名
     * @param level         级别
     * @param thread        线程名
     * @param logger        打印者
     * @param periodSeconds 打印周期，用来在时间窗口内铺开数据
     * @param message       日志正文模板，{code}/{id}/{fast}/{slow}/{wait} 是占位符
     */
    private record LogTemplate(String serviceName, String level, String thread, String logger,
                               int periodSeconds, String message) {
    }

    private static final List<LogTemplate> TEMPLATES = List.of(
            // ===== 被监控业务：短链接服务（正常流量日志）=====
            new LogTemplate("shortlink-service", "INFO", "http-nio-8081-exec-2",
                    "c.a.s.controller.ShortLinkController", 3,
                    "创建短链成功 code={code} longUrl=https://www.example.com/path/to/very/long/url/{id} cost={fast}ms"),

            new LogTemplate("shortlink-service", "INFO", "http-nio-8081-exec-5",
                    "c.a.s.controller.ShortLinkController", 5,
                    "短链跳转成功 code={code} cost={fast}ms"),

            // ===== 故障链第 1 环：Redis 超时（最早的信号，级别只是 WARN，容易被忽略）=====
            new LogTemplate("shortlink-service", "WARN", "lettuce-nioEventLoop-4-1",
                    "c.a.s.service.RedisCacheService", 20,
                    "Redis 命令超时 command=GET key=shortlink:code:{code} timeout=2000ms"),

            // ===== 故障链第 2 环：连接池被打满，waiting 持续上涨 =====
            new LogTemplate("shortlink-service", "WARN", "HikariPool-1 housekeeper",
                    "com.zaxxer.hikari.pool.HikariPool", 30,
                    "HikariPool-1 - Pool stats (total=20, active=20, idle=0, waiting={wait})"),

            // ===== 故障链第 3 环：拿不到数据库连接，抛异常 =====
            new LogTemplate("shortlink-service", "ERROR", "http-nio-8081-exec-7",
                    "c.a.s.service.ShortLinkService", 45,
                    "创建短链失败 cause=java.sql.SQLTransientConnectionException: HikariPool-1 - "
                            + "Connection is not available, request timed out after 30000ms"),

            // ===== 故障链第 4 环：对外表现为 500 =====
            new LogTemplate("shortlink-service", "ERROR", "http-nio-8081-exec-9",
                    "c.a.s.controller.ShortLinkController", 45,
                    "POST /api/shortlink/create 响应状态=500 cost={slow}ms"),

            // ===== 对照组服务：用来验证 serviceName 过滤是真的生效，而不是假装生效 =====
            new LogTemplate("shortlink-admin", "INFO", "http-nio-8083-exec-1",
                    "c.a.s.admin.AdminController", 60,
                    "后台管理页访问 /admin/dashboard cost={fast}ms")
    );

    /**
     * 检索日志（对应真实实现里的 ES bool query）。
     *
     * @param serviceName 服务名，空表示不限制
     * @param level       级别，空表示不限制
     * @param keyword     关键字（对 message 做忽略大小写的包含匹配），空表示不限制
     * @param from        窗口起点
     * @param to          窗口终点
     * @param limit       最多返回条数
     * @return 命中日志，按时间倒序
     */
    public List<LogEntry> search(String serviceName, String level, String keyword,
                                 LocalDateTime from, LocalDateTime to, int limit) {
        List<LogEntry> hits = new ArrayList<>();
        int scanned = 0;

        for (LogTemplate template : TEMPLATES) {
            // 条件 1：服务名精确匹配（等价于 ES 的 term query on serviceName）
            if (isNotBlank(serviceName) && !template.serviceName().equalsIgnoreCase(serviceName)) {
                continue;
            }
            // 条件 2：级别匹配（等价于 term query on level）
            if (isNotBlank(level) && !template.level().equalsIgnoreCase(level)) {
                continue;
            }

            // 条件 3：时间范围 + 关键字（等价于 range query on timestamp + match query on message）
            LocalDateTime cursor = from.withNano(0);
            while (!cursor.isAfter(to) && scanned < MAX_SCAN) {
                String message = renderMessage(template.message());
                scanned++;
                if (!isNotBlank(keyword) || message.toLowerCase().contains(keyword.toLowerCase())) {
                    hits.add(new LogEntry(
                            cursor.format(TIME_FORMATTER),
                            template.level(),
                            template.serviceName(),
                            template.thread(),
                            template.logger(),
                            randomTraceId(),
                            message));
                }
                cursor = cursor.plusSeconds(template.periodSeconds());
            }
        }

        // 按时间倒序：运维排查永远先看最新的日志
        // 这里能直接比字符串，因为 "yyyy-MM-dd HH:mm:ss.SSS" 的字典序 == 时间序
        hits.sort(Comparator.comparing(LogEntry::timestamp).reversed());

        return hits.size() > limit ? new ArrayList<>(hits.subList(0, limit)) : hits;
    }

    /** 当前可检索的服务列表。Agent 传错服务名时用它给出提示，避免模型反复用错的参数重试。 */
    public List<String> knownServices() {
        return TEMPLATES.stream().map(LogTemplate::serviceName).distinct().sorted().toList();
    }

    @Override
    public String sourceName() {
        return "mock-es（内存模板合成）";
    }

    /** 把模板里的占位符替换成随机但合理的值，让日志看起来是"真"的 */
    private String renderMessage(String template) {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        return template
                .replace("{code}", randomCode())
                .replace("{id}", String.valueOf(random.nextInt(1, 99999)))
                .replace("{fast}", String.valueOf(random.nextInt(3, 80)))
                .replace("{slow}", String.valueOf(random.nextInt(30010, 30090)))
                .replace("{wait}", String.valueOf(random.nextInt(8, 19)));
    }

    /** 生成 6 位短码，和短链接业务的 code 长度保持一致 */
    private String randomCode() {
        String alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
        StringBuilder sb = new StringBuilder(6);
        ThreadLocalRandom random = ThreadLocalRandom.current();
        for (int i = 0; i < 6; i++) {
            sb.append(alphabet.charAt(random.nextInt(alphabet.length())));
        }
        return sb.toString();
    }

    /** 生成 16 位十六进制 traceId，模拟 SkyWalking / Sleuth 的链路 ID */
    private String randomTraceId() {
        return Long.toHexString(ThreadLocalRandom.current().nextLong(0x1000000000000000L, Long.MAX_VALUE))
                + Long.toHexString(ThreadLocalRandom.current().nextLong(0x1000000000000000L, Long.MAX_VALUE));
    }

    private boolean isNotBlank(String value) {
        return value != null && !value.isBlank();
    }
}
