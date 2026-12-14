package com.zhiyuan.kb.agent.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.config.ChatProperties;
import com.zhiyuan.kb.rerank.RerankService;
import com.zhiyuan.kb.rerank.RerankedChunk;
import com.zhiyuan.kb.retrieval.RetrievalService;
import com.zhiyuan.kb.retrieval.model.FusedChunk;
import com.zhiyuan.kb.retrieval.model.RetrievedChunk;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * KnowledgeSearchTool 单元测试（mock RetrievalService / RerankService）：检索参数、topK 夹取、
 * citations/summary JSON 结构、空结果与非法参数。
 */
@ExtendWith(MockitoExtension.class)
class KnowledgeSearchToolTest {

    @Mock
    private RetrievalService retrievalService;

    @Mock
    private RerankService rerankService;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private ChatProperties chatProperties;

    private KnowledgeSearchTool tool;

    @BeforeEach
    void setUp() {
        chatProperties = new ChatProperties();
        chatProperties.setTopK(5);
        chatProperties.setRetrievalCandidates(10);
        tool = new KnowledgeSearchTool(retrievalService, rerankService, chatProperties, objectMapper);
    }

    @Test
    void execute_defaultTopK_buildsCitationsAndSummary() throws Exception {
        FusedChunk first = fused(101L, 11L, "评测体系.md", 0, "指标", "Recall@5 衡量前 5 条结果中的相关文档比例。");
        FusedChunk second = fused(102L, 12L, "部署手册.md", 1, "", "启动前必须设置环境变量 DASHSCOPE_API_KEY。");
        when(retrievalService.retrieve("Recall@5", 10, 10)).thenReturn(List.of(first, second));
        when(rerankService.rerank(eq("Recall@5"), anyList(), eq(5))).thenReturn(List.of(
                new RerankedChunk(first, 0.92, 1, true),
                new RerankedChunk(second, 0.61, 2, true)));

        JsonNode result = objectMapper.readTree(tool.execute(Map.of("query", "  Recall@5  ")));

        assertThat(result.path("query").asText()).isEqualTo("Recall@5");
        assertThat(result.path("total").asInt()).isEqualTo(2);
        JsonNode citations = result.path("citations");
        assertThat(citations).hasSize(2);

        JsonNode c1 = citations.get(0);
        assertThat(c1.path("index").asInt()).isEqualTo(1);
        assertThat(c1.path("chunkId").asLong()).isEqualTo(101L);
        assertThat(c1.path("documentId").asLong()).isEqualTo(11L);
        assertThat(c1.path("documentName").asText()).isEqualTo("评测体系.md");
        assertThat(c1.path("chunkIndex").asInt()).isEqualTo(0);
        assertThat(c1.path("heading").asText()).isEqualTo("指标");
        assertThat(c1.path("content").asText()).isEqualTo("Recall@5 衡量前 5 条结果中的相关文档比例。");

        JsonNode c2 = citations.get(1);
        assertThat(c2.path("index").asInt()).isEqualTo(2);
        assertThat(c2.path("chunkId").asLong()).isEqualTo(102L);
        assertThat(c2.path("documentName").asText()).isEqualTo("部署手册.md");
        assertThat(c2.path("heading").asText()).isEmpty();
        assertThat(c2.path("content").asText()).isEqualTo("启动前必须设置环境变量 DASHSCOPE_API_KEY。");

        assertThat(result.path("summary").asText()).isEqualTo(
                "[1] 评测体系.md · 指标：Recall@5 衡量前 5 条结果中的相关文档比例。\n"
                        + "[2] 部署手册.md：启动前必须设置环境变量 DASHSCOPE_API_KEY。");

        // 与问答链路相同：先多取候选（candidates=10 → fusedLimit=max(topK, candidates)=10），再 rerank 取 topK=5
        verify(retrievalService).retrieve("Recall@5", 10, 10);
        ArgumentCaptor<List<FusedChunk>> fusedCaptor = ArgumentCaptor.forClass(List.class);
        verify(rerankService).rerank(eq("Recall@5"), fusedCaptor.capture(), eq(5));
        assertThat(fusedCaptor.getValue()).containsExactly(first, second);
    }

    @Test
    void execute_longContent_summaryIsAbbreviatedButCitationKeepsFullContent() throws Exception {
        String longContent = "甲".repeat(200);
        FusedChunk chunk = fused(101L, 11L, "长文档.md", 3, "章节", longContent);
        when(retrievalService.retrieve("长内容", 10, 10)).thenReturn(List.of(chunk));
        when(rerankService.rerank(eq("长内容"), anyList(), eq(5)))
                .thenReturn(List.of(new RerankedChunk(chunk, 0.9, 1, true)));

        JsonNode result = objectMapper.readTree(tool.execute(Map.of("query", "长内容")));

        String content = result.path("citations").get(0).path("content").asText();
        assertThat(content).hasSize(200).isEqualTo(longContent);
        String summary = result.path("summary").asText();
        // 摘要片段截断到 120 字符 + 省略号
        assertThat(summary).isEqualTo("[1] 长文档.md · 章节：" + "甲".repeat(120) + "…");
    }

    @Test
    void execute_topKFromArgs_isPassedToRerankAndTruncatesExtraResults() throws Exception {
        List<FusedChunk> fused = new ArrayList<>();
        List<RerankedChunk> reranked = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            FusedChunk chunk = fused(100L + i, 10L + i, "文档" + i + ".md", i, "标题" + i, "内容" + i);
            fused.add(chunk);
            reranked.add(new RerankedChunk(chunk, 0.9 - i * 0.1, i, true));
        }
        when(retrievalService.retrieve("q", 10, 10)).thenReturn(fused);
        when(rerankService.rerank(eq("q"), anyList(), eq(3))).thenReturn(reranked);

        JsonNode result = objectMapper.readTree(tool.execute(Map.of("query", "q", "topK", 3)));

        assertThat(result.path("total").asInt()).isEqualTo(3);
        assertThat(result.path("citations")).hasSize(3);
        assertThat(result.path("citations").get(2).path("chunkId").asLong()).isEqualTo(103L);
        verify(rerankService).rerank(eq("q"), anyList(), eq(3));
    }

    @Test
    void execute_topKAsStringOrDouble_isParsed() throws Exception {
        FusedChunk first = fused(101L, 11L, "A.md", 0, "标题", "内容");
        FusedChunk second = fused(102L, 12L, "B.md", 1, "标题", "内容");
        when(retrievalService.retrieve(anyString(), anyInt(), anyInt())).thenReturn(List.of(first, second));
        when(rerankService.rerank(eq("q1"), anyList(), eq(2))).thenReturn(List.of(
                new RerankedChunk(first, 0.9, 1, true), new RerankedChunk(second, 0.8, 2, true)));
        when(rerankService.rerank(eq("q2"), anyList(), eq(2))).thenReturn(List.of(
                new RerankedChunk(first, 0.9, 1, true), new RerankedChunk(second, 0.8, 2, true)));

        JsonNode stringTopK = objectMapper.readTree(tool.execute(Map.of("query", "q1", "topK", "2")));
        JsonNode doubleTopK = objectMapper.readTree(tool.execute(Map.of("query", "q2", "topK", 2.0)));

        assertThat(stringTopK.path("total").asInt()).isEqualTo(2);
        assertThat(doubleTopK.path("total").asInt()).isEqualTo(2);
        verify(rerankService).rerank(eq("q1"), anyList(), eq(2));
        verify(rerankService).rerank(eq("q2"), anyList(), eq(2));
    }

    @Test
    void execute_topKOutOfRange_isClamped() throws Exception {
        FusedChunk chunk = fused(101L, 11L, "A.md", 0, "标题", "内容");
        when(retrievalService.retrieve(eq("q"), anyInt(), anyInt())).thenReturn(List.of(chunk));
        when(rerankService.rerank(eq("q"), anyList(), anyInt()))
                .thenAnswer(invocation -> List.of(new RerankedChunk(chunk, 0.9, 1, true)));

        tool.execute(Map.of("query", "q", "topK", 99));
        tool.execute(Map.of("query", "q", "topK", 0));
        tool.execute(Map.of("query", "q", "topK", "abc"));

        ArgumentCaptor<Integer> topNCaptor = ArgumentCaptor.forClass(Integer.class);
        verify(rerankService, org.mockito.Mockito.times(3)).rerank(eq("q"), anyList(), topNCaptor.capture());
        assertThat(topNCaptor.getAllValues()).containsExactly(10, 1, 5);
    }

    @Test
    void execute_emptyRetrieval_returnsZeroCitations() throws Exception {
        when(retrievalService.retrieve("无结果", 10, 10)).thenReturn(List.of());
        when(rerankService.rerank(eq("无结果"), anyList(), eq(5))).thenReturn(List.of());

        JsonNode result = objectMapper.readTree(tool.execute(Map.of("query", "无结果")));

        assertThat(result.path("query").asText()).isEqualTo("无结果");
        assertThat(result.path("total").asInt()).isZero();
        assertThat(result.path("citations").isArray()).isTrue();
        assertThat(result.path("citations")).isEmpty();
        assertThat(result.path("summary").asText()).isEmpty();
    }

    @Test
    void execute_nullHeadingAndContent_degradeToEmptyStrings() throws Exception {
        FusedChunk chunk = fused(101L, 11L, null, null, null, null);
        when(retrievalService.retrieve("q", 10, 10)).thenReturn(List.of(chunk));
        when(rerankService.rerank(eq("q"), anyList(), eq(5)))
                .thenReturn(List.of(new RerankedChunk(chunk, 0.9, 1, true)));

        JsonNode result = objectMapper.readTree(tool.execute(Map.of("query", "q")));

        JsonNode citation = result.path("citations").get(0);
        assertThat(citation.path("documentName").asText()).isEmpty();
        assertThat(citation.path("heading").asText()).isEmpty();
        assertThat(citation.path("content").asText()).isEmpty();
        assertThat(result.path("summary").asText()).isEqualTo("[1] ：");
    }

    @Test
    void execute_missingOrBlankQuery_throwsWithoutTouchingServices() {
        assertThatThrownBy(() -> tool.execute(Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("knowledge_search 缺少必填参数 query");
        assertThatThrownBy(() -> tool.execute(Map.of("query", "   ")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("knowledge_search 缺少必填参数 query");
        assertThatThrownBy(() -> tool.execute(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("knowledge_search 缺少必填参数 query");
        verifyNoInteractions(retrievalService, rerankService);
    }

    @Test
    void nameDescriptionAndSchema_followToolContract() {
        assertThat(tool.name()).isEqualTo("knowledge_search");
        assertThat(tool.name()).isEqualTo(KnowledgeSearchTool.NAME);
        assertThat(tool.description()).contains("知识库");

        Map<String, Object> schema = tool.parametersSchema();
        assertThat(schema.get("type")).isEqualTo("object");
        assertThat(schema.get("required")).isEqualTo(List.of("query"));
        @SuppressWarnings("unchecked")
        Map<String, Object> properties = (Map<String, Object>) schema.get("properties");
        assertThat(properties).containsKeys("query", "topK");
        @SuppressWarnings("unchecked")
        Map<String, Object> topK = (Map<String, Object>) properties.get("topK");
        assertThat(topK.get("type")).isEqualTo("integer");
        assertThat(topK.get("minimum")).isEqualTo(1);
        assertThat(topK.get("maximum")).isEqualTo(10);
    }

    @Test
    void execute_rerankScoreBelowThreshold_returnsNoCitationsAndNote() throws Exception {
        // 知识库外问题（如天气）：rerank 最高分 0.05 < min-score 0.2 → 不把弱相关片段当引用
        FusedChunk weak = fused(101L, 11L, "DEMO.md", 0, "简介", "知源知识库是一个 RAG 文档问答平台。");
        when(retrievalService.retrieve("今天北京天气怎么样？", 10, 10)).thenReturn(List.of(weak));
        when(rerankService.rerank(eq("今天北京天气怎么样？"), anyList(), eq(5)))
                .thenReturn(List.of(new RerankedChunk(weak, 0.05, 1, true)));

        JsonNode result = objectMapper.readTree(tool.execute(Map.of("query", "今天北京天气怎么样？")));

        assertThat(result.path("total").asInt()).isZero();
        assertThat(result.path("citations")).isEmpty();
        assertThat(result.path("summary").asText()).isEmpty();
        assertThat(result.path("note").asText()).isEqualTo(KnowledgeSearchTool.NO_RELEVANT_EVIDENCE_NOTE);
    }

    @Test
    void execute_rerankDegraded_lowOrMissingVectorScore_returnsNoCitations() throws Exception {
        // Rerank 降级（rerankApplied=false）时退回看向量余弦：低于阈值或缺失都按「无相关资料」处理
        FusedChunk lowVector = fused(101L, 11L, "A.md", 0, "标题", "内容");
        lowVector.addVector(1, 0.12, 0.016);
        FusedChunk missingVector = fused(102L, 12L, "B.md", 0, "标题", "内容");
        when(retrievalService.retrieve("低向量", 10, 10)).thenReturn(List.of(lowVector));
        when(rerankService.rerank(eq("低向量"), anyList(), eq(5)))
                .thenReturn(List.of(new RerankedChunk(lowVector, 0.016, 1, false)));
        when(retrievalService.retrieve("无向量", 10, 10)).thenReturn(List.of(missingVector));
        when(rerankService.rerank(eq("无向量"), anyList(), eq(5)))
                .thenReturn(List.of(new RerankedChunk(missingVector, 0.033, 1, false)));

        JsonNode lowResult = objectMapper.readTree(tool.execute(Map.of("query", "低向量")));
        JsonNode missingResult = objectMapper.readTree(tool.execute(Map.of("query", "无向量")));

        assertThat(lowResult.path("total").asInt()).isZero();
        assertThat(lowResult.path("citations")).isEmpty();
        assertThat(lowResult.path("note").asText()).isEqualTo(KnowledgeSearchTool.NO_RELEVANT_EVIDENCE_NOTE);
        assertThat(missingResult.path("total").asInt()).isZero();
        assertThat(missingResult.path("citations")).isEmpty();
        assertThat(missingResult.path("note").asText()).isEqualTo(KnowledgeSearchTool.NO_RELEVANT_EVIDENCE_NOTE);
    }

    @Test
    void execute_rerankDegraded_highVectorScore_keepsCitations() throws Exception {
        // Rerank 降级但向量相似度达标（0.85 >= 0.2）→ 正常返回引用，不写 note
        FusedChunk strong = fused(101L, 11L, "A.md", 0, "标题", "内容");
        strong.addVector(1, 0.85, 0.016);
        when(retrievalService.retrieve("q", 10, 10)).thenReturn(List.of(strong));
        when(rerankService.rerank(eq("q"), anyList(), eq(5)))
                .thenReturn(List.of(new RerankedChunk(strong, 0.016, 1, false)));

        JsonNode result = objectMapper.readTree(tool.execute(Map.of("query", "q")));

        assertThat(result.path("total").asInt()).isEqualTo(1);
        assertThat(result.path("citations")).hasSize(1);
        assertThat(result.has("note")).isFalse();
    }

    // ---------------------------------------------------------------- helpers

    private static FusedChunk fused(long chunkId, long documentId, String documentName, Integer chunkIndex,
                                    String heading, String content) {
        RetrievedChunk retrieved = new RetrievedChunk();
        retrieved.setChunkId(chunkId);
        retrieved.setDocumentId(documentId);
        retrieved.setDocumentName(documentName);
        retrieved.setChunkIndex(chunkIndex);
        retrieved.setHeading(heading);
        retrieved.setContent(content);
        retrieved.setScore(0.5);
        retrieved.setRank(1);
        return new FusedChunk(retrieved);
    }
}
