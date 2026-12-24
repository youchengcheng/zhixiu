package com.ycc.zhixiucloud.ai;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.ycc.zhixiucloud.common.exception.BizException;
import com.ycc.zhixiucloud.common.result.ResultCode;
import com.ycc.zhixiucloud.entity.RepairKnowledge;
import com.ycc.zhixiucloud.mapper.RepairKnowledgeMapper;
import com.ycc.zhixiucloud.response.CitationItem;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 每个知识检索入口共用有效性检查和分数刻度。 */
@Service
public class KnowledgeSearchService {

    private static final int QUERY_MAX_CHARS = 1000;
    private static final int MAX_CANDIDATES = 100;

    private final ObjectProvider<KnowledgeVectorStores> storesProvider;
    private final RepairKnowledgeMapper knowledgeMapper;
    private final double threshold;

    public KnowledgeSearchService(ObjectProvider<KnowledgeVectorStores> storesProvider,
                                  RepairKnowledgeMapper knowledgeMapper,
                                  @Value("${repair.ai.knowledge-vector.similarity-threshold:0.75}") double threshold) {
        if (!(threshold >= 0.5 && threshold <= 1)) {
            throw new IllegalArgumentException("知识检索相关性阈值须在 0.5 至 1 之间");
        }
        this.storesProvider = storesProvider;
        this.knowledgeMapper = knowledgeMapper;
        this.threshold = threshold;
    }

    public Optional<QuickGuide> exactQuickGuide(String question) {
        String text = compact(question);
        // 只做发布内容的原文检索。比较、多问题和否定描述没有唯一短答案，保留原向量链路。
        if (text.matches(".*(?:比较|区别|分别|不是|排除|除了|另外|以及|两个故障).*")) {
            return Optional.empty();
        }
        var topics = knowledgeMapper.selectList(Wrappers.<RepairKnowledge>lambdaQuery()
                .select(RepairKnowledge::getId, RepairKnowledge::getTitle)
                .eq(RepairKnowledge::getStatus, 1).eq(RepairKnowledge::getVectorized, 1));
        var ids = topics.stream().filter(topic -> matchesTopic(text, topic)).map(RepairKnowledge::getId).toList();
        if (ids.isEmpty()) return Optional.empty();

        var guides = knowledgeMapper.selectBatchIds(ids).stream()
                .filter(row -> Integer.valueOf(1).equals(row.getStatus()) && Integer.valueOf(1).equals(row.getVectorized()))
                .filter(row -> matchesTopic(text, row) && StringUtils.hasText(row.getContent()))
                .map(row -> readGuide(row, text)).flatMap(Optional::stream).limit(2).toList();
        // 两篇资料都匹配时由向量检索和模型继续判断。只发布唯一匹配原文的来源。
        return guides.size() == 1 ? Optional.of(guides.get(0)) : Optional.empty();
    }

    private static boolean matchesTopic(String question, RepairKnowledge topic) {
        String title = compact(Objects.toString(topic.getTitle(), "").replaceFirst("^[0-9]+[ ._、-]*", ""));
        return title.length() >= 4 && question.contains(title.substring(0, 4));
    }

    private static Optional<QuickGuide> readGuide(RepairKnowledge source, String question) {
        var lines = source.getContent().lines().map(String::strip).toList();
        // 标签可能保存在文章元信息，也可能是文首的作者标签。至少两个独立标签同时命中。
        String tags = Objects.toString(source.getTags(), "") + "," + lines.stream()
                .filter(line -> line.startsWith("> 标签：")).findFirst().orElse("").replaceFirst("^> 标签：", "");
        long matched = Arrays.stream(tags.split("[,，、;；]")).map(KnowledgeSearchService::compact)
                .filter(tag -> tag.length() >= 2 && question.contains(tag)).distinct().limit(2).count();
        if (matched < 2) return Optional.empty();
        int start = lines.indexOf("## 快速判断");
        if (start < 0) return Optional.empty();
        StringBuilder quote = new StringBuilder();
        for (String line : lines.subList(start + 1, lines.size())) {
            if (line.startsWith("#")) break;
            if (line.isBlank()) continue;
            // 完整保留作者编写的短指引。过长或含其它格式的段落交给模型，避免截断处置要点。
            if (!line.startsWith("- ") || quote.length() + line.length() > 650) return Optional.empty();
            quote.append(line).append('\n');
        }
        return quote.length() < 30 ? Optional.empty()
                : Optional.of(new QuickGuide(quote.toString().strip(),
                new CitationItem(source.getId().toString(), source.getTitle())));
    }

    private static String compact(String text) {
        return text.replaceAll("[\\s\\p{P}]+", "");
    }

    public record QuickGuide(String text, CitationItem citation) {}

    public List<Document> search(String query, int topK) {
        KnowledgeVectorStores stores = storesProvider.getIfAvailable();
        if (stores == null) {
            throw BizException.of(ResultCode.AI_INVOKE_FAILED, "AI 能力未启用，请先配置 AI API Key");
        }
        if (!StringUtils.hasText(query)) {
            return List.of();
        }
        boolean pgvector = stores.provider() == KnowledgeVectorStores.Provider.PGVECTOR;
        List<Document> candidates = stores.activeStore().similaritySearch(SearchRequest.builder()
                .query(query.length() > QUERY_MAX_CHARS ? query.substring(0, QUERY_MAX_CHARS) : query)
                .topK(Math.min(MAX_CANDIDATES, topK * 4))
                .similarityThreshold(pgvector ? 2 * threshold - 1 : threshold)
                .build());
        List<Long> ids = candidates.stream().map(KnowledgeChunks::knowledgeId)
                .filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return List.of();
        }
        Map<Long, RepairKnowledge> knowledge = knowledgeMapper.selectBatchIds(ids).stream()
                .filter(row -> Integer.valueOf(1).equals(row.getStatus()) && Integer.valueOf(1).equals(row.getVectorized()))
                .collect(Collectors.toMap(RepairKnowledge::getId, Function.identity()));

        return candidates.stream()
                .filter(chunk -> knowledge.containsKey(KnowledgeChunks.knowledgeId(chunk)))
                .filter(chunk -> !pgvector || KnowledgeChunks.hasCurrentVersion(
                        chunk, knowledge.get(KnowledgeChunks.knowledgeId(chunk))))
                .filter(chunk -> chunk.getScore() != null
                        && normalizedScore(chunk.getScore(), pgvector) + 1e-12 >= threshold)
                .limit(topK)
                .map(chunk -> withCurrentKnowledge(chunk, knowledge.get(KnowledgeChunks.knowledgeId(chunk)), pgvector))
                .toList();
    }

    /**
     * 多条检索词分别检索后合并，保证多主题提问能覆盖不同知识条目。
     *
     * <p>单条检索词直接复用单路检索；多条时按检索词数量分摊条数，
     * 合并后按分片 ID 去重，上限随检索词数量放宽，避免又退化成只召回一个主题。</p>
     *
     * @param queries 检索词，来自提问拆分
     * @param topK    期望返回的分片条数
     * @return 去重后的分片，可能为空
     */
    public List<Document> search(List<String> queries, int topK) {
        if (queries == null || queries.isEmpty()) {
            return List.of();
        }
        if (queries.size() == 1) {
            return search(queries.get(0), topK);
        }
        int perQuery = Math.max(2, (topK + queries.size() - 1) / queries.size());
        Map<String, Document> merged = new LinkedHashMap<>();
        for (String query : queries) {
            for (Document document : search(query, perQuery)) {
                merged.putIfAbsent(document.getId(), document);
            }
        }
        return merged.values().stream().limit(Math.max(topK, (long) perQuery * queries.size())).toList();
    }

    private double normalizedScore(double score, boolean pgvector) {
        return pgvector ? (score + 1) / 2 : score;
    }

    private Document withCurrentKnowledge(Document chunk, RepairKnowledge knowledge, boolean pgvector) {
        Map<String, Object> metadata = new HashMap<>(chunk.getMetadata());
        metadata.put("knowledgeId", knowledge.getId().toString());
        metadata.put("title", knowledge.getTitle());
        return Document.builder().id(chunk.getId()).text(chunk.getText()).metadata(metadata)
                .score(normalizedScore(chunk.getScore(), pgvector)).build();
    }
}
