package com.zhiyuan.kb.agent.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.config.ChatProperties;
import com.zhiyuan.kb.rerank.RerankService;
import com.zhiyuan.kb.rerank.RerankedChunk;
import com.zhiyuan.kb.retrieval.RetrievalService;
import com.zhiyuan.kb.retrieval.model.FusedChunk;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 知识库检索工具：复用问答链路的混合召回（向量 + BM25 + RRF）与 Rerank，返回引用片段给 Agent 模型。
 *
 * <p>返回 JSON 结构（供模型阅读、也供 AgentService 解析收集引用）：</p>
 * <pre>
 * {
 *   "query": "检索词",
 *   "total": 2,
 *   "citations": [ {"index":1, "chunkId":.., "documentId":.., "documentName":"..", "chunkIndex":.., "heading":"..", "content":"完整原文"} ],
 *   "summary": "[1] 文档名 · 标题：片段摘要（截断）\n[2] ..."
 * }
 * </pre>
 * <p>{@code citations[].index} 从 1 开始编号，模型在回答里用 {@code [n]} 引用；
 * {@code summary} 是每个引用片段的简短摘要文本，便于模型快速判断哪条资料相关。
 * AgentService 会把多轮检索的引用按首次出现顺序重新编号成全局 1..n，并同步改写返回给模型的 JSON。</p>
 */
@Component
public class KnowledgeSearchTool implements AgentTool {

    /** 工具名（AgentService 用它识别知识库检索结果并收集引用）。 */
    public static final String NAME = "knowledge_search";

    /** 未指定 topK 时的默认引用条数。 */
    static final int DEFAULT_TOP_K = 5;

    /** topK 上限（与问答链路一致，避免上下文过长）。 */
    static final int MAX_TOP_K = 10;

    /** summary 中每个片段摘要的最大字符数。 */
    static final int SUMMARY_SEGMENT_CHARS = 120;

    /** 检索结果未达到相关性门槛时的提示（无 citations，模型应如实告知未找到资料）。 */
    static final String NO_RELEVANT_EVIDENCE_NOTE =
            "未检索到与查询相关的知识库内容，请如实告知用户知识库中未找到相关内容，不要编造。";

    private final RetrievalService retrievalService;
    private final RerankService rerankService;
    private final ChatProperties chatProperties;
    private final ObjectMapper objectMapper;

    public KnowledgeSearchTool(RetrievalService retrievalService,
                               RerankService rerankService,
                               ChatProperties chatProperties,
                               ObjectMapper objectMapper) {
        this.retrievalService = retrievalService;
        this.rerankService = rerankService;
        this.chatProperties = chatProperties;
        this.objectMapper = objectMapper;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return "在知识库中检索与查询相关的文档片段，返回带 [n] 引用编号的原文片段与摘要。"
                + "回答知识库相关问题时必须先调用本工具获取资料，再用 [n] 标注引用来源。";
    }

    @Override
    public Map<String, Object> parametersSchema() {
        Map<String, Object> query = new LinkedHashMap<>();
        query.put("type", "string");
        query.put("description", "要在知识库中检索的查询文本，应具体、自包含（可包含关键实体与限定条件）");
        Map<String, Object> topK = new LinkedHashMap<>();
        topK.put("type", "integer");
        topK.put("description", "返回的引用片段数量，默认 " + DEFAULT_TOP_K + "，范围 1~" + MAX_TOP_K);
        topK.put("minimum", 1);
        topK.put("maximum", MAX_TOP_K);
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("query", query);
        properties.put("topK", topK);
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("query"));
        return schema;
    }

    @Override
    public String execute(Map<String, Object> args) {
        Object rawQuery = args == null ? null : args.get("query");
        String query = rawQuery == null ? "" : String.valueOf(rawQuery).trim();
        if (query.isEmpty()) {
            throw new IllegalArgumentException("knowledge_search 缺少必填参数 query");
        }
        int topK = clampTopK(args == null ? null : args.get("topK"));

        // 与 ChatService 相同的检索逻辑：多取候选 → Rerank（不可用时自动降级为 RRF 顺序）→ 取前 topK
        int candidates = Math.max(1, Math.min(100, chatProperties.getRetrievalCandidates()));
        int fusedLimit = Math.min(50, Math.max(topK, candidates));
        List<FusedChunk> fused = retrievalService.retrieve(query, fusedLimit, candidates);
        List<RerankedChunk> reranked = rerankService.rerank(query, fused, topK);
        if (reranked.size() > topK) {
            reranked = reranked.subList(0, topK);
        }
        // 与问答链路（ChatService.shouldRefuse）保持同一套相关性门槛：
        // 精排最高分低于阈值、或 Rerank 降级时向量余弦低于阈值 → 视为知识库没有相关资料，
        // 不把弱相关片段当作引用交给模型（否则模型拒答后仍会被引用摘要兜底成「已找到资料」）。
        if (!hasRelevantEvidence(reranked)) {
            return toJson(query, List.of());
        }

        List<SearchResult> results = new ArrayList<>(reranked.size());
        for (RerankedChunk ranked : reranked) {
            FusedChunk chunk = ranked.getChunk();
            results.add(new SearchResult(
                    chunk.getChunkId(),
                    chunk.getDocumentId(),
                    chunk.getDocumentName() == null ? "" : chunk.getDocumentName(),
                    chunk.getChunkIndex(),
                    chunk.getHeading() == null ? "" : chunk.getHeading(),
                    chunk.getContent() == null ? "" : chunk.getContent()));
        }
        return toJson(query, results);
    }

    /** 把检索结果序列化为工具输出 JSON（citations 全量 + summary 摘要文本）。 */
    private String toJson(String query, List<SearchResult> results) {
        List<Map<String, Object>> citations = new ArrayList<>(results.size());
        StringBuilder summary = new StringBuilder();
        int index = 1;
        for (SearchResult result : results) {
            Map<String, Object> citation = new LinkedHashMap<>();
            citation.put("index", index);
            citation.put("chunkId", result.chunkId());
            citation.put("documentId", result.documentId());
            citation.put("documentName", result.documentName());
            citation.put("chunkIndex", result.chunkIndex());
            citation.put("heading", result.heading());
            citation.put("content", result.content());
            citations.add(citation);

            summary.append('[').append(index).append("] ").append(result.documentName());
            if (!result.heading().isEmpty()) {
                summary.append(" · ").append(result.heading());
            }
            summary.append("：").append(abbreviate(result.content(), SUMMARY_SEGMENT_CHARS)).append('\n');
            index++;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("query", query);
        payload.put("total", citations.size());
        payload.put("citations", citations);
        payload.put("summary", summary.toString().trim());
        if (citations.isEmpty()) {
            payload.put("note", NO_RELEVANT_EVIDENCE_NOTE);
        }
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("序列化知识库检索结果失败", e);
        }
    }

    /**
     * 判断检索结果是否达到「可引用」的相关性门槛，规则与 {@code ChatService.shouldRefuse} 一致：
     * Rerank 生效时看精排分（app.chat.min-score）；Rerank 降级时退回看向量余弦相似度（app.chat.min-vector-score）。
     */
    private boolean hasRelevantEvidence(List<RerankedChunk> reranked) {
        if (reranked.isEmpty()) {
            return false;
        }
        RerankedChunk top = reranked.get(0);
        if (top.isRerankApplied()) {
            return top.getScore() >= chatProperties.getMinScore();
        }
        Double vectorScore = top.getChunk().getVectorScore();
        return vectorScore != null && vectorScore >= chatProperties.getMinVectorScore();
    }

    /** topK 解析：缺省 5；数字或数字字符串接受，非法/越界按默认或边界夹取。 */
    static int clampTopK(Object rawTopK) {
        Integer parsed = null;
        if (rawTopK instanceof Number number) {
            parsed = number.intValue();
        } else if (rawTopK instanceof String text && !text.isBlank()) {
            try {
                parsed = Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
                parsed = null;
            }
        }
        int actual = parsed == null ? DEFAULT_TOP_K : parsed;
        return Math.max(1, Math.min(MAX_TOP_K, actual));
    }

    private static String abbreviate(String text, int maxChars) {
        String normalized = text == null ? "" : text.replaceAll("\\s+", " ").trim();
        if (normalized.length() <= maxChars) {
            return normalized;
        }
        return normalized.substring(0, maxChars) + "…";
    }

    /**
     * 检索结果中的一条切片（从 FusedChunk 提取的纯数据，便于测试断言）。
     */
    public record SearchResult(Long chunkId,
                               Long documentId,
                               String documentName,
                               Integer chunkIndex,
                               String heading,
                               String content) {
    }
}
