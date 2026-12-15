package com.aicoding.opsagent.log.repository;

import com.aicoding.opsagent.log.dto.LogEntry;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 日志数据源抽象：把"日志从哪里来"和"怎么查"解耦。
 *
 * <p>当前有两个实现：
 * <ul>
 *   <li>{@link MockEsLogRepository}：内存里按模板合成日志，开箱即用（默认）</li>
 *   <li>{@link FileLogRepository}：读取被监控项目的真实日志文件（设置
 *       {@code ops-agent.log.source=file} 启用）</li>
 * </ul>
 * 上层 {@code LogQueryService} 只依赖这个接口 —— 以后接 ELK/ES，
 * 只需要再写一个实现，业务层和 Agent 侧一行都不用改。
 */
public interface LogSource {

    /**
     * 按条件检索日志，返回按时间倒序、最多 limit 条的结果。
     *
     * @param serviceName 服务名，空表示不限制
     * @param level       级别，空表示不限制
     * @param keyword     正文关键字（忽略大小写），空表示不限制
     * @param from        查询窗口起点（含）
     * @param to          查询窗口终点（含）
     * @param limit       最多返回条数
     */
    List<LogEntry> search(String serviceName, String level, String keyword,
                          LocalDateTime from, LocalDateTime to, int limit);

    /** 当前数据源里可检索的服务名列表，用于给 Agent 的引导提示 */
    List<String> knownServices();

    /** 数据源名称：启动日志和排查时用来确认当前生效的是 mock 还是 file */
    String sourceName();
}
