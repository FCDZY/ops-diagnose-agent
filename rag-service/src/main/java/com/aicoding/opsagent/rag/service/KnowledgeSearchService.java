package com.aicoding.opsagent.rag.service;

import com.aicoding.opsagent.rag.dto.KnowledgeDoc;
import com.aicoding.opsagent.rag.dto.KnowledgeQueryRequest;
import com.aicoding.opsagent.rag.dto.KnowledgeSearchResult;
import com.aicoding.opsagent.rag.repository.KnowledgeRepository;
import com.huaban.analysis.jieba.JiebaSegmenter;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 知识库检索业务层：支持三种检索模式（P2）。
 *
 * <pre>
 *   keyword —— 关键词粗召回 + 加权打分（P0 就有的基线实现）
 *   vector  —— 整句 Embedding + Redis Stack 向量 KNN 检索
 *   hybrid  —— 关键词 + 向量两路召回，用 RRF（倒数排名融合）合并排序
 * </pre>
 *
 * <p>为什么三种都要实现，而不是直接上混合检索？
 * 面试里"为什么要做混合检索"是必问题，但张嘴说"混合更好"没有说服力。
 * 把 keyword / vector / hybrid 做成同一套 HTTP 接口下的一个 mode 参数，
 * 同一份 20 题评测集跑三遍，答案就在报告里——这就是工程化对比。
 *
 * <p>分词为什么用 jieba？
 * 中文没有空格，关键词检索必须切词。不引入分词器就只能靠模型给"已经拆好的词"，
 * 那样 B 档（拿用户原句直接检索）会大面积漏召回（实测 hit@1 只有 81.3%）。
 * 引入 jieba 后同一个查询 "连接池超时是怎么回事" 能切出 ["连接池", "超时", "回事"]，
 * B 档 hit@1 直接到 93.8%，多花的只是一个本地 jar 依赖，没有任何外部服务。
 * （更彻底的做法是换 ES/MySQL 全文索引，本项目文档量小，BM25 和向量库都是"以后再说"）
 *
 * <p>为什么打分要做在 Java 而不是 SQL 里？
 * "标题权重高于正文"这种规则属于业务语义，写进 SQL 会变成一坨 CASE WHEN 难以维护；
 * 候选集已经被粗召回压到很小（几篇），Java 里打分成本可以忽略。
 * 这是典型的"数据库做集合过滤，应用层做业务规则"的分工。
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

    /**
     * RRF 融合的平滑常数（Reciprocal Rank Fusion）。
     * 经验值 60：分母变大后排名靠后的文档分数差异变小，避免某一侧检索单方面主导；
     * RRF 只关心"排名"不关心"原始分数量纲"，所以关键词分数和向量相似度可以放心合并。
     */
    private static final int RRF_K = 60;

    private static final JiebaSegmenter SEGMENTER = new JiebaSegmenter();

    public static final String MODE_KEYWORD = "keyword";
    public static final String MODE_VECTOR = "vector";
    public static final String MODE_HYBRID = "hybrid";

    private final KnowledgeRepository knowledgeRepository;
    private final KnowledgeVectorService knowledgeVectorService;

    public KnowledgeSearchService(KnowledgeRepository knowledgeRepository,
                                  KnowledgeVectorService knowledgeVectorService) {
        this.knowledgeRepository = knowledgeRepository;
        this.knowledgeVectorService = knowledgeVectorService;
    }

    public KnowledgeSearchResult search(KnowledgeQueryRequest request) {
        long begin = System.currentTimeMillis();

        String query = request == null ? null : request.query();
        String category = request == null ? null : request.category();
        String mode = normalizeMode(request == null ? null : request.mode());
        int limit = (request != null && request.limit() != null && request.limit() > 0)
                ? Math.min(request.limit(), MAX_LIMIT) : DEFAULT_LIMIT;
        List<String> terms = splitTerms(query);

        // ---------- 边界：没给关键词就没法检索 ----------
        if (terms.isEmpty()) {
            return new KnowledgeSearchResult(query, mode, List.of(), 0,
                    System.currentTimeMillis() - begin,
                    "query 不能为空。请传入故障关键词，例如：连接池 超时 / HikariPool / Redis 超时 / Full GC。"
                            + "知识库现有分类：" + knowledgeRepository.listCategories(),
                    List.of());
        }

        return switch (mode) {
            case MODE_VECTOR -> searchVector(query, terms, category, limit, begin);
            case MODE_HYBRID -> searchHybrid(query, terms, category, limit, begin);
            default -> searchKeyword(query, mode, terms, category, limit, begin);
        };
    }

    // ==================== keyword：关键词召回 + 加权打分 ====================

    private KnowledgeSearchResult searchKeyword(String query, String mode, List<String> terms,
                                                String category, int limit, long begin) {
        List<KnowledgeRepository.KnowledgeRow> candidates =
                knowledgeRepository.coarseRecall(terms, category, RECALL_ROW_LIMIT);

        List<KnowledgeDoc> docs = candidates.stream()
                .map(row -> toDoc(row, terms, score(row, terms)))
                .filter(doc -> doc.score() > 0)
                .sorted(Comparator.comparingInt(KnowledgeDoc::score).reversed())
                .limit(limit)
                .toList();

        long tookMs = System.currentTimeMillis() - begin;
        return new KnowledgeSearchResult(query, mode, terms, docs.size(), tookMs, buildTip(docs), docs);
    }

    // ==================== vector：整句 Embedding + Redis 向量检索 ====================

    private KnowledgeSearchResult searchVector(String query, List<String> terms,
                                               String category, int limit, long begin) {
        if (!knowledgeVectorService.available()) {
            return fallbackToKeyword(query, MODE_VECTOR, terms, category, limit, begin);
        }

        // 多取一些候选：Redis 向量库这边没有按 category 过滤（metadata 没进过滤条件），
        // 回查 MySQL 后在 Java 层过滤分类，所以候选数乘 4。
        List<KnowledgeVectorService.VectorHit> hits =
                knowledgeVectorService.search(query, Math.max(limit * 4, 10));

        Map<Long, KnowledgeRepository.KnowledgeRow> rowMap = new HashMap<>();
        for (KnowledgeRepository.KnowledgeRow row :
                knowledgeRepository.findByIds(hits.stream().map(KnowledgeVectorService.VectorHit::docId).toList())) {
            rowMap.put(row.id(), row);
        }

        List<KnowledgeDoc> docs = new ArrayList<>();
        for (KnowledgeVectorService.VectorHit hit : hits) {
            KnowledgeRepository.KnowledgeRow row = rowMap.get(hit.docId());
            if (row == null) {
                continue;
            }
            if (category != null && !category.isBlank() && !category.equals(row.category())) {
                continue;
            }
            // 向量相似度 0~1 转成整数分，复用 KnowledgeDoc 的 int score 字段
            int intScore = (int) Math.round(hit.similarity() * 1000);
            docs.add(toDoc(row, terms, intScore));
            if (docs.size() >= limit) {
                break;
            }
        }

        long tookMs = System.currentTimeMillis() - begin;
        return new KnowledgeSearchResult(query, MODE_VECTOR, terms, docs.size(), tookMs, buildTip(docs), docs);
    }

    // ==================== hybrid：两路召回 + RRF 融合 ====================

    private KnowledgeSearchResult searchHybrid(String query, List<String> terms,
                                               String category, int limit, long begin) {
        if (!knowledgeVectorService.available()) {
            return fallbackToKeyword(query, MODE_HYBRID, terms, category, limit, begin);
        }

        int topK = Math.max(limit * 3, 6);

        // 1) 关键词一路：粗召回 + 打分，取前 topK
        List<KnowledgeRepository.KnowledgeRow> kwTop = knowledgeRepository
                .coarseRecall(terms, category, RECALL_ROW_LIMIT).stream()
                .map(row -> new ScoredRow(row, score(row, terms)))
                .filter(s -> s.score() > 0)
                .sorted(Comparator.comparingInt(ScoredRow::score).reversed())
                .limit(topK)
                .map(ScoredRow::row)
                .toList();

        // 2) 向量一路：取前 topK（回查 MySQL 拿到分类做过滤）
        List<KnowledgeVectorService.VectorHit> vecHits =
                knowledgeVectorService.search(query, topK);
        Map<Long, KnowledgeRepository.KnowledgeRow> vecRows = new HashMap<>();
        for (KnowledgeRepository.KnowledgeRow row :
                knowledgeRepository.findByIds(vecHits.stream().map(KnowledgeVectorService.VectorHit::docId).toList())) {
            vecRows.put(row.id(), row);
        }

        // 3) RRF 融合：rank 从 1 开始，fused = Σ 1 / (k + rank)
        Map<Long, Double> fused = new HashMap<>();
        Map<Long, KnowledgeRepository.KnowledgeRow> allRows = new LinkedHashMap<>();

        for (int i = 0; i < kwTop.size(); i++) {
            KnowledgeRepository.KnowledgeRow row = kwTop.get(i);
            allRows.putIfAbsent(row.id(), row);
            fused.merge(row.id(), 1.0 / (RRF_K + i + 1), Double::sum);
        }

        int vecRank = 0;
        for (KnowledgeVectorService.VectorHit hit : vecHits) {
            KnowledgeRepository.KnowledgeRow row = vecRows.get(hit.docId());
            if (row == null) {
                continue;
            }
            if (category != null && !category.isBlank() && !category.equals(row.category())) {
                continue;
            }
            vecRank++;
            allRows.putIfAbsent(row.id(), row);
            fused.merge(row.id(), 1.0 / (RRF_K + vecRank), Double::sum);
        }

        List<KnowledgeDoc> docs = allRows.values().stream()
                .map(row -> toDoc(row, terms, (int) Math.round(fused.getOrDefault(row.id(), 0.0) * 10000)))
                .sorted(Comparator.comparingInt(KnowledgeDoc::score).reversed())
                .limit(limit)
                .toList();

        long tookMs = System.currentTimeMillis() - begin;
        return new KnowledgeSearchResult(query, MODE_HYBRID, terms, docs.size(), tookMs, buildTip(docs), docs);
    }

    /**
     * 向量能力不可用（H2 演示 profile / 没配 Embedding key）时回退到关键词检索。
     * 返回值里 mode 仍然标记请求的模式，并在 tip 里说明已回退 —— 让调用方和评测报告都能看出来。
     */
    private KnowledgeSearchResult fallbackToKeyword(String query, String mode, List<String> terms,
                                                    String category, int limit, long begin) {
        KnowledgeSearchResult keyword = searchKeyword(query, MODE_KEYWORD, terms, category, limit, begin);
        return new KnowledgeSearchResult(keyword.query(), mode, keyword.matchedTerms(), keyword.total(),
                keyword.tookMs(),
                "向量检索未启用（未配置 Embedding key 或 Redis 不可达），已自动回退为 keyword 检索",
                keyword.docs());
    }

    /** 策略名归一化：未知值一律当作 keyword，保证不传 mode 的老调用方行为不变 */
    public static String normalizeMode(String mode) {
        if (mode == null || mode.isBlank()) {
            return MODE_KEYWORD;
        }
        return switch (mode.trim().toLowerCase(Locale.ROOT)) {
            case MODE_VECTOR -> MODE_VECTOR;
            case MODE_HYBRID -> MODE_HYBRID;
            default -> MODE_KEYWORD;
        };
    }

    private record ScoredRow(KnowledgeRepository.KnowledgeRow row, int score) {
    }

    /** 行对象 -> 对外文档对象：这一步算 snippet，分数由调用方传入（关键词分或向量分） */
    private KnowledgeDoc toDoc(KnowledgeRepository.KnowledgeRow row, List<String> terms, int score) {
        return new KnowledgeDoc(
                row.id(), row.title(), row.category(), row.keywords(),
                row.symptom(), row.cause(), row.solution(),
                score,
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
     * 向量检索没有命中的"原词"（语义相似不等于字面包含），这时退化成方案开头作为片段。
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
     * 用 jieba 把查询切成关键词。
     *
     * <p>P0 版本只按空格/标点切，并注释说"依赖调用方（大模型）给出已经拆好的词"。
     * 评测证明这条路在 B 档（拿用户原句直接检索）会大面积漏召回，所以 P1 改成 jieba 切词，
     * 这也是"先建评测基线、再动手优化"的直接收益。
     */
    private List<String> splitTerms(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        List<String> terms = SEGMENTER.sentenceProcess(query).stream()
                .filter(this::isUsefulTerm)
                .distinct()
                .toList();
        // 如果切词后一个有效词都没有（比如整句都是标点或纯疑问词），退化成整句兜底
        if (terms.isEmpty()) {
            String trimmed = query.trim();
            return trimmed.isEmpty() ? List.of() : List.of(trimmed);
        }
        return terms;
    }

    /** 过滤停用词和噪声：单字（"的""了"）基本没有区分度；英文单词和数字保留（HikariPool、500、GC） */
    private boolean isUsefulTerm(String term) {
        if (term == null) {
            return false;
        }
        String trimmed = term.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        // 中文单字过滤掉（jieba 会把"的""了""吗"切成单字），英文/数字单字保留
        if (trimmed.length() == 1) {
            char c = trimmed.charAt(0);
            if (c < 128 && Character.isLetterOrDigit(c)) {
                return true;
            }
            return false;
        }
        return !STOP_WORDS.contains(trimmed);
    }

    /** 疑问词/虚词停用表：切词后会带出一堆"怎么""如何""最近""出现"之类的词，会干扰打分 */
    private static final java.util.Set<String> STOP_WORDS = java.util.Set.of(
            "怎么", "如何", "为什么", "什么", "哪里", "哪个", "是不是", "有没有", "能否", "可以",
            "一下", "这个", "那个", "这些", "那些", "我们", "你们", "最近", "出现", "现在",
            "目前", "情况", "问题", "的时候", "时候", "应该", "需要", "帮我", "帮忙", "看看",
            "一下吗", "一下呀", "对吧", "呢", "吗", "啊", "吧", "了", "的", "地", "得",
            "和", "与", "及", "或", "在", "是", "有", "我", "你", "他", "她", "它", "但", "而且");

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
