package com.aicoding.opsagent.rag.service;

import com.aicoding.opsagent.rag.dto.KnowledgeDoc;
import com.aicoding.opsagent.rag.dto.KnowledgeQueryRequest;
import com.aicoding.opsagent.rag.dto.KnowledgeSearchResult;
import com.aicoding.opsagent.rag.repository.KnowledgeRepository;
import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 知识库检索业务层：把"粗召回"的结果变成"按相关度排序的文档 + 命中片段"。
 *
 * <p>整条链路（面试按这个顺序讲就行）：
 * <pre>
 *   1. 分词     query "数据库连接池 超时"        -> ["数据库连接池", "超时"]
 *   2. 粗召回   SQL LIKE 捞候选（可能 3~5 篇）    -> List&lt;KnowledgeRow&gt;
 *   3. 打分     标题命中权重 5、关键词 3、现象/根因 2、方案 1，累加
 *   4. 片段     找到关键词在正文里的位置，截前后各 60 字作为"命中证据"
 *   5. 截断     按分数倒序取 topK（默认 3），防止把模型上下文撑爆
 * </pre>
 *
 * <p>为什么评分要做在 Java 而不是 SQL 里？
 * 因为"标题权重高于正文"这种规则属于业务语义，写进 SQL 会变成一坨
 * CASE WHEN 难以维护；而候选集已经被粗召回压到很小（几篇），Java 里打分成本可以忽略。
 * 这是典型的"数据库做它擅长的集合过滤，应用层做业务规则"的分工。
 */
@Service
public class KnowledgeSearchService {

    /** 默认返回文档数：知识库文档很长，3 篇已经足够支撑一份诊断报告 */
    private static final int DEFAULT_LIMIT = 3;

    /** 上限：再多就是给大模型灌水了 */
    private static final int MAX_LIMIT = 5;

    /** SQL 层粗召回最多取多少行（相当于给 LIKE 查询加一道保险） */
    private static final int RECALL_ROW_LIMIT = 50;

    /** 片段：关键词前后各取多少个字符 */
    private static final int SNIPPET_PADDING = 60;

    // ===== 各字段的命中权重（面试如果问"怎么定的"，答：标题最能代表故障主题，给最高；
    //       解决方案是最终要用的内容但太长容易误命中，权重最低）=====
    private static final int WEIGHT_TITLE = 5;
    private static final int WEIGHT_KEYWORDS = 3;
    private static final int WEIGHT_SYMPTOM = 2;
    private static final int WEIGHT_CAUSE = 2;
    private static final int WEIGHT_SOLUTION = 1;

    /**
     * 覆盖度加成：每命中一个查询词就额外加这么多分。
     *
     * <p>为什么需要它？纯加权词频有个典型缺陷：<b>长文档靠单个高频词刷分</b>。
     * 实测例子：查"数据库连接池 超时"时，"Redis 命令超时"那篇因为正文里"超时"出现多次，
     * 得分反超了真正讲连接池的文档。
     * 加上覆盖度加成后，"两个词都命中"的文档会明显胜出，
     * 这也符合人的直觉：能同时解释你提到的多个线索的文档，才是你要找的那篇。
     *
     * <p>（更严谨的做法是 BM25 的 IDF 加权 + 文档长度归一化，
     * 但那需要统计全库词频，对几十篇的知识库属于过度设计，这里用覆盖度做一个低成本近似。）
     */
    private static final int COVERAGE_BONUS = 10;

    private final KnowledgeRepository knowledgeRepository;

    public KnowledgeSearchService(KnowledgeRepository knowledgeRepository) {
        this.knowledgeRepository = knowledgeRepository;
    }

    public KnowledgeSearchResult search(KnowledgeQueryRequest request) {
        long begin = System.currentTimeMillis();

        String query = request == null ? null : request.query();
        String category = request == null ? null : request.category();
        List<String> terms = splitTerms(query);

        // ---------- 边界：没给关键词就没法检索，直接告诉 Agent 该怎么传 ----------
        if (terms.isEmpty()) {
            return new KnowledgeSearchResult(query, List.of(), 0,
                    System.currentTimeMillis() - begin,
                    "query 不能为空。请传入故障关键词，例如：数据库连接池 超时 / HikariPool / Redis 超时 / Full GC。"
                            + "知识库现有分类：" + knowledgeRepository.listCategories(),
                    List.of());
        }

        // ---------- 1. 粗召回 ----------
        List<KnowledgeRepository.KnowledgeRow> candidates =
                knowledgeRepository.coarseRecall(terms, category, RECALL_ROW_LIMIT);

        // ---------- 2~4. 打分 + 片段 + 排序截断 ----------
        int limit = (request.limit() != null && request.limit() > 0)
                ? Math.min(request.limit(), MAX_LIMIT) : DEFAULT_LIMIT;

        List<KnowledgeDoc> docs = candidates.stream()
                .map(row -> toDoc(row, terms))
                .filter(doc -> doc.score() > 0)                  // 理论上粗召回出来的都 >0，兜个底
                .sorted(Comparator.comparingInt(KnowledgeDoc::score).reversed())
                .limit(limit)
                .toList();

        long tookMs = System.currentTimeMillis() - begin;
        return new KnowledgeSearchResult(query, terms, docs.size(), tookMs, buildTip(docs), docs);
    }

    /** 行对象 -> 对外文档对象：这一步算 score 和 snippet */
    private KnowledgeDoc toDoc(KnowledgeRepository.KnowledgeRow row, List<String> terms) {
        return new KnowledgeDoc(
                row.id(), row.title(), row.category(), row.keywords(),
                row.symptom(), row.cause(), row.solution(),
                score(row, terms),
                buildSnippet(row, terms));
    }

    /**
     * 相关性打分：对每个关键词，在各字段里统计出现次数并乘以权重，累加后再加"覆盖度加成"。
     * 这是一个"加权词频 + 查询词覆盖度"的朴素模型 —— 没有 BM25 的 IDF 和长度归一化，
     * 但在只有几十篇文档的知识库里，效果差距可以忽略，可解释性反而更好。
     */
    private int score(KnowledgeRepository.KnowledgeRow row, List<String> terms) {
        int total = 0;
        int matchedTermCount = 0;

        for (String term : terms) {
            String t = term.toLowerCase(Locale.ROOT);
            int termScore = countOccurrences(row.title(), t) * WEIGHT_TITLE
                    + countOccurrences(row.keywords(), t) * WEIGHT_KEYWORDS
                    + countOccurrences(row.symptom(), t) * WEIGHT_SYMPTOM
                    + countOccurrences(row.cause(), t) * WEIGHT_CAUSE
                    + countOccurrences(row.solution(), t) * WEIGHT_SOLUTION;
            if (termScore > 0) {
                matchedTermCount++;
            }
            total += termScore;
        }

        // 命中越多查询词，说明这篇文档越能解释用户提出的多个线索
        return total + matchedTermCount * COVERAGE_BONUS;
    }

    /** 统计子串出现次数（忽略大小写）。注意 term 必须非空，否则会死循环 —— 上面 splitTerms 已过滤空串 */
    private int countOccurrences(String text, String lowerTerm) {
        if (text == null || text.isBlank() || lowerTerm.isEmpty()) {
            return 0;
        }
        String lowerText = text.toLowerCase(Locale.ROOT);
        int count = 0;
        int index = 0;
        while ((index = lowerText.indexOf(lowerTerm, index)) >= 0) {
            count++;
            index += lowerTerm.length();
        }
        return count;
    }

    /**
     * 抽取命中片段：找到第一个命中的关键词，取它前后各 60 个字符。
     * 作用是给 Agent 一个"为什么这篇被检索到"的证据，方便它判断该不该采信这篇文档。
     */
    private String buildSnippet(KnowledgeRepository.KnowledgeRow row, List<String> terms) {
        String text = row.symptom() + " " + row.cause() + " " + row.solution();
        String lowerText = text.toLowerCase(Locale.ROOT);

        for (String term : terms) {
            int index = lowerText.indexOf(term.toLowerCase(Locale.ROOT));
            if (index >= 0) {
                int start = Math.max(0, index - SNIPPET_PADDING);
                int end = Math.min(text.length(), index + term.length() + SNIPPET_PADDING);
                return (start > 0 ? "…" : "") + text.substring(start, end) + (end < text.length() ? "…" : "");
            }
        }
        // 只在标题或关键词字段命中（正文里没有原词），就退化成"方案开头"
        return row.solution().length() > 120 ? row.solution().substring(0, 120) + "…" : row.solution();
    }

    /**
     * 把查询串拆成关键词。
     * 中文没有空格，这里不做分词（HMM/Jieba 属于额外依赖），
     * 而是依赖调用方（大模型）给出"已经拆好的词"—— 这恰好是 LLM 擅长的。
     * 我们只负责按空格和常见中文标点切开，并去掉重复项。
     */
    private List<String> splitTerms(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        return Arrays.stream(query.split("[\\s,，、;；/|]+"))
                .map(String::trim)
                .filter(term -> !term.isEmpty())
                .distinct()
                .toList();
    }

    /** 没查到文档时给 Agent 的引导语：告诉它库里有什么，避免它拿同一个词反复重试 */
    private String buildTip(List<KnowledgeDoc> docs) {
        if (!docs.isEmpty()) {
            return null;
        }
        return "没有匹配的知识文档。建议：1) 换用更通用的故障术语（如用“连接池”代替具体的异常全名）；"
                + "2) 拆成多个关键词分别检索；3) 去掉 category 限定。"
                + "知识库现有分类：" + knowledgeRepository.listCategories()
                + "；现有文档：" + knowledgeRepository.listTitles();
    }
}
