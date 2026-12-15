package com.aicoding.opsagent.rag.repository;

import com.aicoding.opsagent.rag.dto.KnowledgeImportRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 知识库持久化层（MySQL）。
 *
 * <p>这里只做一件事：<b>粗召回</b>（把可能相关的文档从库里捞出来）。
 * 真正决定"哪篇最相关"的打分和片段抽取放在 Service 层用 Java 做 ——
 * 因为 SQL 里没法优雅地表达"标题命中权重 5、正文命中权重 1"这种业务规则。
 *
 * <p>面试点：为什么不用 MySQL 全文索引（FULLTEXT）？
 * 因为 MySQL 的默认全文索引对中文分词支持很差（需要 ngram parser 且效果一般），
 * 中文场景更常见的做法是交给 ES（IK 分词）或向量检索。
 * 演示项目用 LIKE 做粗召回足够，但要知道它的代价：<b>LOWER(col) LIKE '%x%' 无法使用索引</b>，
 * 数据量上万行就会明显变慢，所以只适合小规模知识库。
 */
@Repository
public class KnowledgeRepository {

    /**
     * 数据库行 -> 领域对象。score / snippet 是检索阶段算出来的，不在表里，所以这里留空。
     * 刻意用独立的 Row 记录而不是直接复用 KnowledgeDoc：
     * 让"存储模型"和"对外返回模型"解耦，以后加字段不会互相牵连。
     */
    public record KnowledgeRow(
            long id,
            String title,
            String category,
            String keywords,
            String symptom,
            String cause,
            String solution
    ) {
    }

    private static final String COLUMNS = "id, title, category, keywords, symptom, cause, solution";

    private static final RowMapper<KnowledgeRow> ROW_MAPPER = (rs, rowNum) -> new KnowledgeRow(
            rs.getLong("id"),
            rs.getString("title"),
            rs.getString("category"),
            rs.getString("keywords"),
            rs.getString("symptom"),
            rs.getString("cause"),
            rs.getString("solution"));

    private final JdbcTemplate jdbcTemplate;

    public KnowledgeRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 粗召回：SQL LIKE 把命中了任意一个关键词的文档捞出来。
     *
     * <p>生成的 SQL 形如：
     * <pre>
     *   SELECT ... FROM ops_knowledge
     *   WHERE (LOWER(title) LIKE ? OR LOWER(keywords) LIKE ? OR LOWER(symptom) LIKE ?
     *          OR LOWER(cause) LIKE ? OR LOWER(solution) LIKE ?)
     *      OR (......下一个词......)
     *     AND category = ?          -- category 有值时才拼
     * </pre>
     * 用 LOWER() 是为了让 MySQL 和 H2 的行为一致（MySQL 默认排序规则本身不区分大小写，
     * 而 H2 的 LIKE 区分大小写，不加 LOWER 会出现"MySQL 能查到、H2 查不到"的诡异问题）。
     *
     * @param terms    已拆分并去重的关键词；为空表示不按关键词过滤（走兜底全量）
     * @param category 分类过滤，可为空
     * @param rowLimit SQL 层返回行数上限，防止关键词很宽时把整张表捞回来
     */
    public List<KnowledgeRow> coarseRecall(List<String> terms, String category, int rowLimit) {
        StringBuilder sql = new StringBuilder("SELECT ").append(COLUMNS).append(" FROM ops_knowledge");
        List<Object> params = new ArrayList<>();

        if (!terms.isEmpty()) {
            sql.append(" WHERE (");
            for (int i = 0; i < terms.size(); i++) {
                if (i > 0) {
                    sql.append(" OR ");
                }
                // 一个词要匹配 5 个字段，所以是 "(... OR ... OR ...)" 的分组
                sql.append("(LOWER(title) LIKE ? OR LOWER(keywords) LIKE ? OR LOWER(symptom) LIKE ?")
                        .append(" OR LOWER(cause) LIKE ? OR LOWER(solution) LIKE ?)");
                String like = "%" + terms.get(i).toLowerCase(Locale.ROOT) + "%";
                for (int j = 0; j < 5; j++) {
                    params.add(like);
                }
            }
            sql.append(")");
        }

        if (category != null && !category.isBlank()) {
            sql.append(terms.isEmpty() ? " WHERE " : " AND ").append("category = ?");
            params.add(category);
        }

        // 演示库只有几行，LIMIT 主要用于防御"关键词为空 + 表被灌满"的极端情况
        sql.append(" LIMIT ?");
        params.add(rowLimit);

        return jdbcTemplate.query(sql.toString(), ROW_MAPPER, params.toArray());
    }

    /** 知识库里现有的全部分类，用于给 Agent 提示可选范围 */
    public List<String> listCategories() {
        return jdbcTemplate.queryForList("SELECT DISTINCT category FROM ops_knowledge ORDER BY category", String.class);
    }

    /** 知识库里全部文档标题，用于"没查到时"告诉 Agent 库里到底有什么 */
    public List<String> listTitles() {
        return jdbcTemplate.queryForList("SELECT title FROM ops_knowledge ORDER BY id", String.class);
    }

    /** 文档总数，方便联调时确认 data.sql 是否初始化成功 */
    public int count() {
        Integer total = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM ops_knowledge", Integer.class);
        return total == null ? 0 : total;
    }

    /** 全量文档：向量索引重建时用（演示库只有 6 篇，直接全量读毫无压力） */
    public List<KnowledgeRow> findAll() {
        return jdbcTemplate.query("SELECT " + COLUMNS + " FROM ops_knowledge ORDER BY id", ROW_MAPPER);
    }

    /**
     * 按 id 批量查文档：向量检索只返回文档 id（外加一个相似度分数），
     * 需要回查 MySQL 拿到标题/现象/根因/方案这些完整字段，拼成 KnowledgeDoc 返回给 Agent。
     */
    public List<KnowledgeRow> findByIds(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        return jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM ops_knowledge WHERE id IN (" + placeholders + ")",
                ROW_MAPPER, ids.toArray());
    }

    /**
     * 保存/更新一篇知识文档（按 title 幂等：相同标题覆盖更新，不会重复插入）。
     *
     * @return 文档 id；重复导入时返回原 id
     */
    public long save(KnowledgeImportRequest request) {
        List<Long> existing = jdbcTemplate.queryForList(
                "SELECT id FROM ops_knowledge WHERE title = ?", Long.class, request.title());
        if (!existing.isEmpty()) {
            long id = existing.get(0);
            jdbcTemplate.update(
                    "UPDATE ops_knowledge SET category = ?, keywords = ?, symptom = ?, cause = ?, solution = ? WHERE id = ?",
                    request.category(), request.keywords(), request.symptom(), request.cause(), request.solution(), id);
            return id;
        }
        Long nextId = jdbcTemplate.queryForObject(
                "SELECT COALESCE(MAX(id), 0) + 1 FROM ops_knowledge", Long.class);
        long id = nextId == null ? 1 : nextId;
        jdbcTemplate.update(
                "INSERT INTO ops_knowledge (id, title, category, keywords, symptom, cause, solution) VALUES (?, ?, ?, ?, ?, ?, ?)",
                id, request.title(), request.category(), request.keywords(),
                request.symptom(), request.cause(), request.solution());
        return id;
    }
}
