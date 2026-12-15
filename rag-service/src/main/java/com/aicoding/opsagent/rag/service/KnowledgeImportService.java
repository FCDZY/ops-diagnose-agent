package com.aicoding.opsagent.rag.service;

import com.aicoding.opsagent.rag.dto.KnowledgeImportRequest;
import com.aicoding.opsagent.rag.dto.KnowledgeImportResult;
import com.aicoding.opsagent.rag.repository.KnowledgeRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 真实知识库导入：把 Markdown 运维手册解析成结构化文档写入 MySQL / 向量库。
 *
 * <p>之前知识库只有 data.sql 里写死的 6 篇种子文档；这里补上"文档从哪来"的入口：
 * <ol>
 *   <li><b>启动时批量导入</b>：扫描 {@code ops-agent.rag.import-dir} 目录下所有 .md 文件；</li>
 *   <li><b>接口导入</b>：{@code POST /api/rag/documents} 提交单篇结构化文档；
 *       {@code POST /api/rag/import} 手动触发一次目录导入并重建向量索引。</li>
 * </ol>
 *
 * <p>Markdown 约定格式（缺字段会被跳过并打印告警，不会让一条坏文档拖垮启动）：
 * <pre>
 *   # 标题
 *   分类: 中间件
 *   关键词: RocketMQ, 消息堆积
 *   ## 现象
 *   ...
 *   ## 根因
 *   ...
 *   ## 处置
 *   ...
 * </pre>
 */
@Service
public class KnowledgeImportService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeImportService.class);

    private static final Pattern META_LINE = Pattern.compile("^(分类|关键词|category|keywords)\\s*[:：]\\s*(.*)$");

    private final KnowledgeRepository knowledgeRepository;
    private final KnowledgeVectorService knowledgeVectorService;
    private final String importDir;
    private final boolean importOnStartup;

    public KnowledgeImportService(KnowledgeRepository knowledgeRepository,
                                  KnowledgeVectorService knowledgeVectorService,
                                  @Value("${ops-agent.rag.import-dir:knowledge}") String importDir,
                                  @Value("${ops-agent.rag.import-on-startup:true}") boolean importOnStartup) {
        this.knowledgeRepository = knowledgeRepository;
        this.knowledgeVectorService = knowledgeVectorService;
        this.importDir = importDir;
        this.importOnStartup = importOnStartup;
    }

    /**
     * 启动时导入目录里的 Markdown 手册。
     * 顺序放在 HIGHEST_PRECEDENCE，确保后续的向量自动重建（LOWEST_PRECEDENCE）能看到新文档。
     */
    @Order(Ordered.HIGHEST_PRECEDENCE)
    @EventListener(ApplicationReadyEvent.class)
    public void importOnStartup() {
        if (!importOnStartup) {
            return;
        }
        try {
            DirImport result = importDirectory(importDir);
            if (result.imported() > 0 || result.skipped() > 0) {
                log.info("知识库启动导入完成: dir={}, 导入={} 篇, 跳过={} 篇",
                        importDir, result.imported(), result.skipped());
            }
        } catch (Exception e) {
            // 导入失败不能影响服务启动：data.sql 的种子文档和关键词检索仍然可用
            log.warn("知识库启动导入失败（不影响已有知识库）：{}", e.getMessage());
        }
    }

    /** 手动触发目录批量导入，并重建向量索引（POST /api/rag/import） */
    public KnowledgeImportResult importFromDirectory() {
        long begin = System.currentTimeMillis();
        DirImport dirImport = importDirectory(importDir);
        int indexed = knowledgeVectorService.reindex();
        long tookMs = System.currentTimeMillis() - begin;
        return new KnowledgeImportResult(dirImport.imported(), dirImport.skipped(), indexed,
                knowledgeVectorService.available(), tookMs);
    }

    /** 导入单篇结构化文档，并重建向量索引（POST /api/rag/documents） */
    public KnowledgeImportResult importDocument(KnowledgeImportRequest request) {
        long begin = System.currentTimeMillis();
        if (request == null || isBlank(request.title())
                || isBlank(request.symptom()) || isBlank(request.cause()) || isBlank(request.solution())) {
            return new KnowledgeImportResult(0, 1, 0, knowledgeVectorService.available(),
                    System.currentTimeMillis() - begin);
        }
        KnowledgeImportRequest normalized = new KnowledgeImportRequest(
                truncate(request.title(), 200),
                isBlank(request.category()) ? "其他" : truncate(request.category(), 50),
                isBlank(request.keywords()) ? truncate(request.title(), 500) : truncate(request.keywords(), 500),
                truncate(request.symptom(), 1000),
                truncate(request.cause(), 1000),
                truncate(request.solution(), 1500));
        knowledgeRepository.save(normalized);
        int indexed = knowledgeVectorService.reindex();
        long tookMs = System.currentTimeMillis() - begin;
        return new KnowledgeImportResult(1, 0, indexed, knowledgeVectorService.available(), tookMs);
    }

    private DirImport importDirectory(String dir) {
        Path dirPath = Path.of(dir);
        if (!Files.isDirectory(dirPath)) {
            log.info("知识库导入目录不存在，跳过: {}", dirPath.toAbsolutePath());
            return new DirImport(0, 0);
        }
        int imported = 0;
        int skipped = 0;
        try (Stream<Path> stream = Files.list(dirPath)) {
            List<Path> files = stream
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".md"))
                    .sorted()
                    .toList();
            for (Path file : files) {
                try {
                    KnowledgeImportRequest request = parseMarkdown(Files.readString(file, StandardCharsets.UTF_8));
                    if (request == null) {
                        log.warn("跳过无法解析的文档（需要 # 标题 + ## 现象/根因/处置）: {}", file.getFileName());
                        skipped++;
                        continue;
                    }
                    knowledgeRepository.save(request);
                    imported++;
                } catch (Exception e) {
                    log.warn("导入文档失败: {}: {}", file.getFileName(), e.getMessage());
                    skipped++;
                }
            }
        } catch (IOException e) {
            log.warn("读取知识库目录失败: {}", dirPath.toAbsolutePath(), e);
        }
        return new DirImport(imported, skipped);
    }

    /**
     * 解析 Markdown 手册。约定：# 标题，分类/关键词行，## 现象 / ## 根因 / ## 处置 三段正文。
     *
     * @return 解析结果；关键信息缺失时返回 null（调用方按 skipped 计数）
     */
    KnowledgeImportRequest parseMarkdown(String markdown) {
        if (isBlank(markdown)) {
            return null;
        }
        String title = null;
        String category = "其他";
        String keywords = null;
        StringBuilder symptom = new StringBuilder();
        StringBuilder cause = new StringBuilder();
        StringBuilder solution = new StringBuilder();
        StringBuilder current = null;

        for (String raw : markdown.split("\\R")) {
            String line = raw.strip();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("# ")) {
                title = line.substring(2).strip();
                continue;
            }
            if (line.startsWith("## ")) {
                String heading = line.substring(3).strip();
                if (heading.contains("现象") || heading.toLowerCase(Locale.ROOT).contains("symptom")) {
                    current = symptom;
                } else if (heading.contains("根因") || heading.contains("原因")
                        || heading.toLowerCase(Locale.ROOT).contains("cause")) {
                    current = cause;
                } else if (heading.contains("处置") || heading.contains("方案")
                        || heading.toLowerCase(Locale.ROOT).contains("solution")) {
                    current = solution;
                } else {
                    current = null;
                }
                continue;
            }
            if (current == null) {
                Matcher matcher = META_LINE.matcher(line);
                if (matcher.matches()) {
                    String key = matcher.group(1);
                    String value = matcher.group(2).strip();
                    if (!value.isEmpty()) {
                        if (key.startsWith("分类") || key.equals("category")) {
                            category = value;
                        } else {
                            keywords = value;
                        }
                    }
                }
                continue;
            }
            current.append(line).append('\n');
        }

        String symptomText = symptom.toString().strip();
        String causeText = cause.toString().strip();
        String solutionText = solution.toString().strip();
        if (isBlank(title) || symptomText.isEmpty() || causeText.isEmpty() || solutionText.isEmpty()) {
            return null;
        }
        return new KnowledgeImportRequest(
                truncate(title, 200),
                truncate(category, 50),
                truncate(isBlank(keywords) ? title : keywords, 500),
                truncate(symptomText, 1000),
                truncate(causeText, 1000),
                truncate(solutionText, 1500));
    }

    private String truncate(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max);
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private record DirImport(int imported, int skipped) {
    }
}
