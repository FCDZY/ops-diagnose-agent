package com.aicoding.opsagent.log.repository;

import com.aicoding.opsagent.log.dto.LogEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 【真实日志文件】日志数据源：直接读取被监控项目（短链接服务）落盘的 Logback 日志文件。
 *
 * <p>启用方式：{@code ops-agent.log.source=file}（或环境变量 LOG_SOURCE=file）。
 * 文件路径由 {@code ops-agent.log.file.path} 配置，默认指向短链接项目的
 * {@code ../short-link/logs/shortlink.log}。
 *
 * <p>解析格式（与短链接项目 application.yml 里的 logging.pattern.file 保持一致）：
 * <pre>
 *   2026-12-15 20:00:01.123 ERROR [http-nio-8080-exec-3] c.a.s.c.ShortLinkController - 日志正文
 * </pre>
 * 以空格/缩进开头的续行（异常堆栈）会拼接回上一条日志的 message，
 * 这样 "Connection is not available" 后面的 caused by 也能被 Agent 看到。
 *
 * <p>为什么每次查询都重新读文件而不是常驻 tail？
 * 这是演示项目：短链日志量不大，重新扫描文件实现简单、结果和文件内容永远一致，
 * 方便面试时"改一行日志 → 再查一次就能看见"。生产环境会换成 Filebeat → ES 或日志平台 API。
 */
@Repository
@ConditionalOnProperty(name = "ops-agent.log.source", havingValue = "file")
public class FileLogRepository implements LogSource {

    private static final Logger log = LoggerFactory.getLogger(FileLogRepository.class);

    private static final DateTimeFormatter TIME_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    /** 主日志行：时间 级别 [线程] logger - 正文（与 Logback pattern.file 对应） */
    private static final Pattern LINE_PATTERN = Pattern.compile(
            "^(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3})\\s+([A-Z]+)\\s+\\[([^\\]]*)]\\s+(\\S+)\\s+-\\s?(.*)$");

    /** 从正文里提取 traceId=traceId（兼容 traceId=xxx 和 traceId: xxx 两种写法） */
    private static final Pattern TRACE_PATTERN = Pattern.compile("traceId[=:]\\s*([0-9a-zA-Z-]{6,})");

    /** 单条日志正文的最大长度：异常堆栈可能很长，截断避免撑爆模型上下文 */
    private static final int MAX_MESSAGE_LENGTH = 2000;

    /** 单次最多扫描的行数，防止文件无限增长时拖慢查询 */
    private static final int MAX_LINES = 20000;

    private final Path logFile;
    private final String serviceName;

    public FileLogRepository(@Value("${ops-agent.log.file.path:../short-link/logs/shortlink.log}") String logFilePath,
                             @Value("${ops-agent.log.file.service-name:shortlink-service}") String serviceName) {
        this.logFile = Path.of(logFilePath);
        this.serviceName = serviceName;
        log.info("文件日志数据源初始化: 文件={}, 服务名={}, 文件存在={}",
                this.logFile.toAbsolutePath(), serviceName, Files.isRegularFile(this.logFile));
    }

    @Override
    public List<LogEntry> search(String serviceName, String level, String keyword,
                                 LocalDateTime from, LocalDateTime to, int limit) {
        if (!Files.isRegularFile(logFile)) {
            log.warn("日志文件不存在，无法查询文件日志: {}", logFile.toAbsolutePath());
            return List.of();
        }

        // 服务名：文件里没有服务名字段，统一用配置的 serviceName 打标；
        // 查别的服务名时直接返回空，由上层 tip 引导 Agent 换服务名。
        if (serviceName != null && !serviceName.isBlank()
                && !serviceName.equalsIgnoreCase(this.serviceName)) {
            return List.of();
        }

        List<LogEntry> all = readEntries();
        String levelUpper = level == null ? null : level.trim().toUpperCase(Locale.ROOT);
        String keywordLower = keyword == null || keyword.isBlank() ? null : keyword.trim().toLowerCase(Locale.ROOT);

        List<LogEntry> matched = new ArrayList<>();
        for (LogEntry entry : all) {
            LocalDateTime timestamp = parseTime(entry.timestamp());
            if (timestamp == null) {
                continue;
            }
            if (timestamp.isBefore(from) || timestamp.isAfter(to)) {
                continue;
            }
            if (levelUpper != null && !levelUpper.isEmpty() && !levelUpper.equalsIgnoreCase(entry.level())) {
                continue;
            }
            if (keywordLower != null
                    && (entry.message() == null || !entry.message().toLowerCase(Locale.ROOT).contains(keywordLower))) {
                continue;
            }
            matched.add(entry);
        }
        return matched.stream()
                .sorted(Comparator.comparing(LogEntry::timestamp).reversed())
                .limit(limit)
                .toList();
    }

    /** 读取整个日志文件（最多 MAX_LINES 行），按行解析并把续行堆栈拼回上一条 */
    private List<LogEntry> readEntries() {
        List<LogEntry> entries = new ArrayList<>();
        try (Stream<String> lines = Files.lines(logFile, StandardCharsets.UTF_8)) {
            List<String> limitLines = lines.limit(MAX_LINES).toList();
            LogAccumulator current = null;
            for (String line : limitLines) {
                if (line == null || line.isBlank()) {
                    continue;
                }
                Matcher matcher = LINE_PATTERN.matcher(line);
                if (matcher.matches()) {
                    if (current != null) {
                        entries.add(current.toEntry());
                    }
                    current = new LogAccumulator(
                            matcher.group(1),
                            matcher.group(2).toUpperCase(Locale.ROOT),
                            matcher.group(3),
                            matcher.group(4),
                            matcher.group(5));
                } else if (current != null) {
                    // 续行（异常堆栈/多行消息）拼接回上一条
                    current.append(line);
                }
            }
            if (current != null) {
                entries.add(current.toEntry());
            }
        } catch (IOException e) {
            log.warn("读取日志文件失败: {}: {}", logFile.toAbsolutePath(), e.getMessage());
        }
        return entries;
    }

    private LocalDateTime parseTime(String timestamp) {
        try {
            return LocalDateTime.parse(timestamp, TIME_FORMATTER);
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public List<String> knownServices() {
        return List.of(serviceName);
    }

    @Override
    public String sourceName() {
        return "file(" + logFile.toAbsolutePath() + ")";
    }

    /** 解析中的一条日志：正文可能跨多行 */
    private final class LogAccumulator {
        private final String timestamp;
        private final String level;
        private final String thread;
        private final String logger;
        private final StringBuilder message;

        LogAccumulator(String timestamp, String level, String thread, String logger, String firstLine) {
            this.timestamp = timestamp;
            this.level = level;
            this.thread = thread;
            this.logger = logger;
            this.message = new StringBuilder(firstLine == null ? "" : firstLine);
        }

        void append(String line) {
            if (message.length() < MAX_MESSAGE_LENGTH) {
                message.append('\n').append(line);
            }
        }

        LogEntry toEntry() {
            String text = message.toString();
            if (text.length() > MAX_MESSAGE_LENGTH) {
                text = text.substring(0, MAX_MESSAGE_LENGTH);
            }
            Matcher traceMatcher = TRACE_PATTERN.matcher(text);
            String traceId = traceMatcher.find() ? traceMatcher.group(1) : "";
            return new LogEntry(timestamp, level, FileLogRepository.this.serviceName,
                    thread, logger, traceId, text);
        }
    }
}
